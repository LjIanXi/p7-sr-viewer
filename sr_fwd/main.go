// srfwd —— 仪表端常驻 SR 取数转发（P2）
//
// 背景：srframe.sh 每帧都 fork 一个 gdbus 进程 + GetAll 全量 317 属性，
// 单帧 380~700 ms，帧率上限 2.5 fps。这里改用 godbus 常驻连接：
//   - GetAll 只在启动/重连时跑一次建初值
//   - 之后只处理 PropertiesChanged，拿到的是 map[string]Variant，不用解文本
//   - 关键属性一变就组一帧推给车机，20~30 fps 量级
//
// 输出格式与 srparse.awk 完全一致（29 行 key=value），车机端不用改。
// 只读仪表 D-Bus，不写任何文件、不碰 fb1，可与现有 p7assist 并存。
package main

import (
	"bufio"
	"flag"
	"fmt"
	"log"
	"math"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/godbus/dbus/v5"
)

const (
	busDest  = "com.xiaopeng.DomainController.Cluster"
	busPath  = "/com/xiaopeng/DomainController/Cluster"
	busIface = "com.xiaopeng.DomainController.Cluster"

	// 对象槽位数：V7..V(6+objSlots) 共 objSlots 行。
	// 帧总行数 = 4（T/G/S/SP）+ objSlots + 4（LS/LL/LP/LO）+ 5（C1..C5）+ 6（S1..S6）
	objSlots   = 20
	frameLines = 4 + objSlots + 4 + 5 + 6
)

var (
	peerAddr = flag.String("peer", "172.20.1.45:7000", "车机接收端 addr:port")
	logPath  = flag.String("log", "/data/sr/log/srfwd.log", "日志文件，空则输出到 stderr")
	minGap   = flag.Duration("gap", 30*time.Millisecond, "两帧之间的最小间隔（限速）")
	keepAlive = flag.Duration("keepalive", 500*time.Millisecond, "无信号时保活发帧间隔，0 关闭")
	// 保活必须明显小于前端"渐隐"阈值（1.5 s）：1 s 的 ticker 与 last 抖动会让
	// 实际间隔变成 ~1.5 s，正好踩线，画面一直处于半透明淡出状态。
)

// normKey 把属性名里的下划线统一成连字符。
//
// 实测（仪表 /data/sr/log/srfwd.log 的 elane keys 列表）：本固件在 D-Bus 上
// 注册的是 host_elane_status_l（下划线），而代码里一直按 host-elane-status-l
// （连字符）查询 → 全部命中不了，LS/LL/LP/LO 恒为 0，且 isKey 判定也失效，
// 只剩 1 Hz 保活帧。godbus 对 key 不做任何转换，所以这里自己做规范化，
// 两种写法都能查到，换固件也不用再改。
func normKey(k string) string { return strings.ReplaceAll(k, "_", "-") }

type snap struct {
	mu  sync.RWMutex
	m   map[string]dbus.Variant
	idx map[string]string // normKey -> 总线上的原始 key
}

func newSnap() *snap {
	return &snap{m: make(map[string]dbus.Variant), idx: make(map[string]string)}
}

func (s *snap) set(k string, v dbus.Variant) {
	n := normKey(k)
	s.mu.Lock()
	s.m[k] = v
	s.idx[n] = k
	s.mu.Unlock()
}

// get 先按原名查，查不到再用规范化索引兜底（兼容下划线/连字符两种写法）
func (s *snap) get(k string) (dbus.Variant, bool) {
	s.mu.RLock()
	v, ok := s.m[k]
	if !ok {
		if raw, hit := s.idx[normKey(k)]; hit {
			v, ok = s.m[raw]
		}
	}
	s.mu.RUnlock()
	return v, ok
}

// isKey 判断这次变化的属性值不值得组帧。仪表 Cluster 上有 317 个属性，
// 车门/灯光/空调变化与 SR 无关，跳过可以省掉大量无用帧。
func isKey(k string) bool {
	n := normKey(k)
	switch n {
	case "host-vcu-raw-car-speed", "host-espeed-limit", "host-vcu-current-gearlev":
		return true
	}
	return strings.HasPrefix(n, "host-elane-") ||
		strings.HasPrefix(n, "host-vehicle-") ||
		strings.HasPrefix(n, "host-lane-cone-")
}

// findBusAddress 运行时发现 session bus。地址里的随机串每次开机都变，不能写死。
// 与 p7assist/instrument/dbus.go 里的同名函数保持同一套顺序。
func findBusAddress() string {
	if v := os.Getenv("DBUS_SESSION_BUS_ADDRESS"); v != "" {
		return v
	}
	if b, err := os.ReadFile("/tmp/dbus_env"); err == nil {
		for _, line := range strings.Split(string(b), "\n") {
			line = strings.TrimSpace(line)
			line = strings.TrimPrefix(line, "export ")
			if strings.HasPrefix(line, "DBUS_SESSION_BUS_ADDRESS=") {
				v := strings.Trim(strings.TrimPrefix(line, "DBUS_SESSION_BUS_ADDRESS="), `"'`)
				if strings.Contains(v, "dbus-") {
					return v
				}
			}
		}
	}
	if paths, _ := filepath.Glob("/tmp/dbus-*"); len(paths) > 0 {
		for _, p := range paths {
			if fi, err := os.Stat(p); err == nil && fi.Mode()&os.ModeSocket != 0 {
				return "unix:path=" + p
			}
		}
	}
	if ents, err := os.ReadDir("/proc"); err == nil {
		for _, e := range ents {
			if _, err := strconv.Atoi(e.Name()); err != nil {
				continue
			}
			b, err := os.ReadFile("/proc/" + e.Name() + "/environ")
			if err != nil {
				continue
			}
			for _, kv := range strings.Split(string(b), "\x00") {
				if strings.HasPrefix(kv, "DBUS_SESSION_BUS_ADDRESS=") {
					v := strings.TrimPrefix(kv, "DBUS_SESSION_BUS_ADDRESS=")
					if strings.Contains(v, "dbus-") {
						return v
					}
				}
			}
		}
	}
	if b, err := os.ReadFile("/proc/net/unix"); err == nil {
		for _, line := range strings.Split(string(b), "\n") {
			if i := strings.Index(line, "@/tmp/dbus-"); i >= 0 {
				return "unix:abstract=" + line[i+1:]
			}
		}
	}
	return ""
}

func connectBus() (*dbus.Conn, error) {
	addr := findBusAddress()
	if addr == "" {
		return nil, fmt.Errorf("no session bus found")
	}
	os.Setenv("DBUS_SESSION_BUS_ADDRESS", addr)
	if c, err := dbus.ConnectSessionBus(); err == nil {
		return c, nil
	}
	return dbus.ConnectSessionBus(dbus.WithAuth(dbus.AuthAnonymous()))
}

// loadAll 拉一次全量属性做初值。
// 顺手把仪表实际提供的 host-vehicle-N-sd-info 槽位号打到日志，便于确认
// 「对象上限到底能开到几台」——避免前端白加没有数据源的槽位。
func loadAll(c *dbus.Conn, s *snap) error {
	obj := c.Object(busDest, dbus.ObjectPath(busPath))
	var props map[string]dbus.Variant
	if err := obj.Call("org.freedesktop.DBus.Properties.GetAll", 0, busIface).Store(&props); err != nil {
		return err
	}
	veh := make(map[int]bool, 16)
	for k, v := range props {
		s.set(k, v)
		nk := normKey(k)
		if !strings.HasPrefix(nk, "host-vehicle-") {
			continue
		}
		rest := strings.TrimPrefix(nk, "host-vehicle-")
		if !strings.HasSuffix(rest, "-sd-info") {
			continue
		}
		numStr := strings.TrimSuffix(rest, "-sd-info")
		if n, err := strconv.Atoi(numStr); err == nil {
			veh[n] = true
		}
	}
	ids := make([]int, 0, len(veh))
	for n := range veh {
		ids = append(ids, n)
	}
	sort.Ints(ids)
	lastSlotReport = fmt.Sprintf("props total=%d, host-vehicle-sd-info slots=%v", len(props), ids)
	return nil
}

// lastSlotReport 保存 loadAll 探测到的槽位清单，由 run 打日志。
var lastSlotReport string

// valStr 把 Variant 转成 srparse.awk 里那种文本形式。
func valStr(v dbus.Variant) string {
	if v.Value() == nil {
		return "0"
	}
	switch x := v.Value().(type) {
	case int32:
		return strconv.FormatInt(int64(x), 10)
	case int64:
		return strconv.FormatInt(x, 10)
	case uint32:
		return strconv.FormatUint(uint64(x), 10)
	case uint64:
		return strconv.FormatUint(x, 10)
	case int16:
		return strconv.FormatInt(int64(x), 10)
	case uint16:
		return strconv.FormatUint(uint64(x), 10)
	case byte:
		return strconv.FormatUint(uint64(x), 10)
	case float64:
		return strconv.FormatFloat(x, 'f', -1, 64)
	case float32:
		return strconv.FormatFloat(float64(x), 'f', -1, 32)
	case bool:
		if x {
			return "1"
		}
		return "0"
	case string:
		return x
	}
	// 数组：仪表把标量包成了四元组 [0, 0, 值, 时间戳]，真实值在下标 2。
	// 实测 host_elane_status_l = [0 0 9 500280632396]（9 才是状态），
	// 直接 fmt.Sprint 会输出 "[0 0 9 5e11]"，车机端解析成全 0。
	// 与 srparse.awk 的 "split 后 n>=3 取 a[3]" 保持同一规则。
	if f := flat(v.Value()); len(f) >= 3 {
		// D-Bus 上会出现 5.55e-17 这种浮点残留（实际就是 0），以及
		// -0.09570999999999996 这种长尾。归零 + 保留 9 位小数，
		// 既保住 c3 这类 1e-7 量级的系数，又不会让每帧多出几十字节。
		if fv, err := strconv.ParseFloat(f[2], 64); err == nil {
			if math.Abs(fv) < 1e-9 {
				return "0"
			}
			return strconv.FormatFloat(math.Round(fv*1e9)/1e9, 'f', -1, 64)
		}
		return f[2]
	}
	return fmt.Sprint(v.Value())
}

// flat 递归展开数组/结构体，得到叶子值的文本序列。
// 仪表把这些字段做成 a(i...d) 之类的容器，展开后按位置取。
func flat(v interface{}) []string {
	switch x := v.(type) {
	case []interface{}:
		out := make([]string, 0, len(x))
		for _, e := range x {
			out = append(out, flat(e)...)
		}
		return out
	case []dbus.Variant:
		out := make([]string, 0, len(x))
		for _, e := range x {
			out = append(out, flat(e.Value())...)
		}
		return out
	case []int32:
		out := make([]string, 0, len(x))
		for _, e := range x {
			out = append(out, strconv.FormatInt(int64(e), 10))
		}
		return out
	case []float64:
		out := make([]string, 0, len(x))
		for _, e := range x {
			out = append(out, strconv.FormatFloat(e, 'f', -1, 64))
		}
		return out
	case dbus.Variant:
		return flat(x.Value())
	}
	return []string{valStr(dbus.MakeVariant(v))}
}

func at(arr []string, i int) string {
	if i < 0 || i >= len(arr) {
		return "0"
	}
	return arr[i]
}

func atof(s string) float64 {
	f, err := strconv.ParseFloat(strings.TrimSpace(s), 64)
	if err != nil {
		return 0
	}
	return f
}

// num 位置输出：mm 精度足够，顺手去掉 -0.59999999999999964 这种浮点尾巴
func num(f float64) string {
	if math.Abs(f) < 1e-9 {
		return "0"
	}
	return strconv.FormatFloat(math.Round(f*1000)/1000, 'f', -1, 64)
}

// field 取一个属性，返回文本；缺失返回 "0"
func (s *snap) field(k string) string {
	v, ok := s.get(k)
	if !ok {
		return "0"
	}
	return valStr(v)
}

// pickArr 递归找一个长度为 n 的纯数字数组，返回它的文本元素。
//
// 目标车字段是嵌套结构，实测：
//
//	host_vehicle_1_sd_info = (0, 0, [2.0, 1.0, -9.0, 10.5, -0.6], int64 2337770218948)
//
// 外层四元组的第 3 个元素才是 [type, valid, ?, x, y]。
// 早期实现把整个值 flat 掉再按下标 0/3/4 取，被外层那两个 0 和末尾时间戳挤位，
// 结果 type 恒为 0、x/y 全错 —— 所有目标车都被判成"无目标"（V7..V11 全是哨兵）。
func pickArr(v interface{}, n int) ([]string, bool) {
	var elems []interface{}
	switch x := v.(type) {
	case []interface{}:
		elems = x
	case []dbus.Variant:
		elems = make([]interface{}, len(x))
		for i, e := range x {
			elems[i] = e.Value()
		}
	case []float64:
		elems = make([]interface{}, len(x))
		for i, e := range x {
			elems[i] = e
		}
	case []int32:
		elems = make([]interface{}, len(x))
		for i, e := range x {
			elems[i] = e
		}
	case []int64:
		elems = make([]interface{}, len(x))
		for i, e := range x {
			elems[i] = e
		}
	default:
		return nil, false
	}
	if len(elems) == n {
		out := make([]string, 0, n)
		ok := true
		for _, e := range elems {
			s, isNum := numStr(e)
			if !isNum {
				ok = false
				break
			}
			out = append(out, s)
		}
		if ok {
			return out, true
		}
	}
	for _, e := range elems {
		if r, hit := pickArr(e, n); hit {
			return r, true
		}
	}
	return nil, false
}

// numStr 把各种数值类型转成文本，非数值返回 false
func numStr(v interface{}) (string, bool) {
	switch x := v.(type) {
	case float64:
		return strconv.FormatFloat(x, 'f', -1, 64), true
	case float32:
		return strconv.FormatFloat(float64(x), 'f', -1, 32), true
	case int32:
		return strconv.FormatInt(int64(x), 10), true
	case int64:
		return strconv.FormatInt(x, 10), true
	case uint32:
		return strconv.FormatUint(uint64(x), 10), true
	case uint64:
		return strconv.FormatUint(x, 10), true
	case int16:
		return strconv.FormatInt(int64(x), 10), true
	case uint16:
		return strconv.FormatUint(uint64(x), 10), true
	case byte:
		return strconv.FormatUint(uint64(x), 10), true
	}
	return "", false
}

// slot 对应 srparse.awk 的 vslot：sd_info = [type, valid, ?, 纵向m, 横向m]
func (s *snap) slot(n int) string {
	v, ok := s.get(fmt.Sprintf("host-vehicle-%d-sd-info", n))
	if !ok {
		return "0,0,-60,-8.0,-128"
	}
	arr, hit := pickArr(v.Value(), 5)
	if !hit {
		return "0,0,-60,-8.0,-128"
	}
	tp := atof(arr[0])
	x := atof(arr[3])
	y := atof(arr[4])
	if tp == 0 || x == 0 {
		return "0,0,-60,-8.0,-128"
	}
	return fmt.Sprintf("%d,0,%s,%s,0", int(tp), num(x), num(y))
}

// triple 对应 srparse.awk 的 triple（调试旁路 S1..S6）
func (s *snap) triple(n int) string {
	v, ok := s.get(fmt.Sprintf("host-vehicle-%d-sd-info", n))
	if !ok {
		return "0,0,0"
	}
	arr, hit := pickArr(v.Value(), 5)
	if !hit {
		return "0,0,0"
	}
	return arr[0] + "," + arr[3] + "," + arr[4]
}

// cone 对应 arr("host-lane-cone_N_info", 1)
func (s *snap) cone(n int) string {
	v, ok := s.get(fmt.Sprintf("host-lane-cone-%d-info", n))
	if !ok {
		return "0"
	}
	return at(flat(v.Value()), 0)
}

func uptime() string {
	b, err := os.ReadFile("/proc/uptime")
	if err != nil {
		return "0"
	}
	f := strings.Fields(string(b))
	if len(f) == 0 {
		return "0"
	}
	return f[0]
}

// build 组一帧 29 行（V7..V16 共 10 个对象）
func (s *snap) build() string {
	var b strings.Builder
	b.Grow(1000)
	g := func(k, v string) { b.WriteString(k); b.WriteByte('='); b.WriteString(v); b.WriteByte('\n') }

	g("T", uptime())
	g("G", s.field("host-vcu-current-gearlev"))
	g("S", s.field("host-vcu-raw-car-speed"))
	g("SP", s.field("host-espeed-limit"))
	// 对象槽位：V7..V26 对应 host-vehicle-1..20（20 个，覆盖仪表可能的全部槽位）。
	// 仪表实发最多 6 个，多余的槽位属性不存在 → slot() 返回哨兵 → 前端不渲染。
	for i := 1; i <= objSlots; i++ {
		g("V"+strconv.Itoa(i+6), s.slot(i))
	}
	g("LS", s.field("host-elane-status-l")+","+s.field("host-elane-status-r")+","+
		s.field("host-elane-status-ll")+","+s.field("host-elane-status-rr"))
	g("LL", s.field("host-elane-line-l")+","+s.field("host-elane-line-r")+","+
		s.field("host-elane-line-ll")+","+s.field("host-elane-line-rr"))
	g("LP", s.field("host-elane-param-l")+","+s.field("host-elane-param-r")+","+
		s.field("host-elane-param-ll")+","+s.field("host-elane-param-rr"))
	g("LO", s.field("host-elane-order-param-1")+","+s.field("host-elane-order-param-2")+","+
		s.field("host-elane-order-param-3"))
	g("C1", s.cone(1))
	g("C2", s.cone(2))
	g("C3", s.cone(3))
	g("C4", s.cone(4))
	g("C5", s.cone(5))
	g("S1", s.triple(1))
	g("S2", s.triple(2))
	g("S3", s.triple(3))
	g("S4", s.triple(4))
	g("S5", s.triple(5))
	g("S6", s.triple(6))
	return b.String()
}

func pingBus(c *dbus.Conn) error {
	return c.BusObject().Call("org.freedesktop.DBus.Peer.Ping", 0).Err
}

// run 一次完整的连接生命周期：连车机 → 连总线 → 初值帧 → 订阅转发
func run(s *snap, lg *log.Logger) error {
	conn, err := net.DialTimeout("tcp", *peerAddr, 3*time.Second)
	if err != nil {
		return fmt.Errorf("tcp dial: %w", err)
	}
	defer conn.Close()
	w := bufio.NewWriterSize(conn, 8192)

	bus, err := connectBus()
	if err != nil {
		return fmt.Errorf("dbus: %w", err)
	}
	defer bus.Close()

	if err := loadAll(bus, s); err != nil {
		return fmt.Errorf("getall: %w", err)
	}

	send := func() error {
		conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		if _, err := w.WriteString(s.build()); err != nil {
			return err
		}
		return w.Flush()
	}
	if err := send(); err != nil {
		return err
	}
	// 首次连接把 elane 相关属性名列出来：万一仪表固件把属性名写成下划线/别的形式，
	// 这里一眼能看出来，不用再去翻 gdbus 输出。
	var ek []string
	s.mu.RLock()
	for k := range s.m {
		if strings.Contains(k, "elane") || strings.Contains(k, "vehicle-1") {
			ek = append(ek, k)
		}
	}
	s.mu.RUnlock()
	lg.Printf("elane keys(%d): %v", len(ek), ek)
	if lastSlotReport != "" {
		lg.Printf("%s", lastSlotReport)
	}
	lg.Printf("connected peer=%s LS=%s LL=%s LP=%s LO=%s",
		*peerAddr,
		s.field("host-elane-status-l"), s.field("host-elane-line-l"),
		s.field("host-elane-param-l"), s.field("host-elane-order-param-1"))

	ch := make(chan *dbus.Signal, 256)
	bus.Signal(ch)
	if err := bus.AddMatchSignal(
		dbus.WithMatchObjectPath(dbus.ObjectPath(busPath)),
		dbus.WithMatchInterface("org.freedesktop.DBus.Properties"),
	); err != nil {
		return fmt.Errorf("match: %w", err)
	}

	ticker := time.NewTicker(*keepAlive / 2)
	if *keepAlive <= 0 {
		ticker = time.NewTicker(time.Hour) // 等于关掉，但保持 select 结构
	}
	defer ticker.Stop()

	last := time.Now()
	frames := 1
	var lastPing time.Time

	for {
		select {
		case sig, ok := <-ch:
			if !ok {
				return fmt.Errorf("signal channel closed")
			}
			if sig == nil || sig.Name != "org.freedesktop.DBus.Properties.PropertiesChanged" || len(sig.Body) < 2 {
				continue
			}
			props, ok := sig.Body[1].(map[string]dbus.Variant)
			if !ok {
				continue
			}
			hit := false
			for k, v := range props {
				s.set(k, v)
				if isKey(k) {
					hit = true
				}
			}
			if !hit || time.Since(last) < *minGap {
				continue
			}
			if err := send(); err != nil {
				return err
			}
			frames++
			last = time.Now()
			if frames%200 == 0 {
				lg.Printf("frames=%d", frames)
			}

		case <-ticker.C:
			// 静止时保活：让车机知道链路还在，同时顺手探一下总线是否还活着
			if time.Since(lastPing) > 5*time.Second {
				if err := pingBus(bus); err != nil {
					return fmt.Errorf("ping: %w", err)
				}
				lastPing = time.Now()
			}
			if time.Since(last) >= *keepAlive {
				if err := send(); err != nil {
					return err
				}
				frames++
				last = time.Now()
			}
		}
	}
}

func main() {
	flag.Parse()

	var out *os.File
	if *logPath != "" {
		os.MkdirAll(filepath.Dir(*logPath), 0755)
		// 单文件上限 2 MB：srboot.sh 每次开机都会删日志，但车机长期不重启时
		// 「车机不可达 → 每秒重试」仍会持续追加（约 5 MB/天），这里兜一层。
		if fi, err := os.Stat(*logPath); err == nil && fi.Size() > 2<<20 {
			if err := os.Truncate(*logPath, 0); err == nil {
				log.Printf("log truncated at %d bytes", fi.Size())
			}
		}
		if f, err := os.OpenFile(*logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0644); err == nil {
			out = f
			defer f.Close()
		}
	}
	if out == nil {
		out = os.Stdout
	}
	lg := log.New(out, "", log.LstdFlags)

	s := newSnap()
	lg.Printf("srfwd start peer=%s gap=%s keepalive=%s", *peerAddr, *minGap, *keepAlive)

	// 失败重试日志限流：同样的错误 60 s 内只记一行。
	// 车机没起/网络断时 run() 会每秒返回一次错误，不限流就是 5 MB/天的日志增长。
	var lastErr string
	var lastErrAt time.Time
	for {
		err := run(s, lg)
		if err != nil {
			msg := "run: " + err.Error()
			now := time.Now()
			if msg != lastErr || now.Sub(lastErrAt) >= time.Minute {
				lg.Printf("%s", msg)
				lastErr, lastErrAt = msg, now
			}
		} else {
			lastErr = ""
		}
		time.Sleep(time.Second)
	}
}
