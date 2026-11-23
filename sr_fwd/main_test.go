package main

import (
	"testing"

	"github.com/godbus/dbus/v5"
)

// 仪表固件在总线上用的是下划线（host_elane_status_l），
// 代码里查的是连字符（host-elane-status-l）。规范化后必须能命中。
func TestSnapUnderScoreKeys(t *testing.T) {
	s := newSnap()
	s.set("host_elane_status_l", dbus.MakeVariant(int32(9)))
	s.set("host_elane_line_l", dbus.MakeVariant(float64(75)))
	s.set("host_vcu_raw_car_speed", dbus.MakeVariant(float64(60.5)))

	if got := s.field("host-elane-status-l"); got != "9" {
		t.Fatalf("LS: 期望 9，得到 %q", got)
	}
	if got := s.field("host-elane-line-l"); got != "75" {
		t.Fatalf("LL: 期望 75，得到 %q", got)
	}
	if got := s.field("host-vcu-raw-car-speed"); got != "60.5" {
		t.Fatalf("S: 期望 60.5，得到 %q", got)
	}
}

// 反过来也要成立：总线上是连字符，代码查下划线。
func TestSnapDashKeys(t *testing.T) {
	s := newSnap()
	s.set("host-elane-order-param-1", dbus.MakeVariant(float64(0.02)))
	if got := s.field("host_elane_order_param_1"); got != "0.02" {
		t.Fatalf("LO: 期望 0.02，得到 %q", got)
	}
}

// 仪表把标量包成四元组 [0, 0, 值, 时间戳]，必须取下标 2。
// 实测：host_elane_status_l = [0 0 9 500280632396]
func TestValStrArray(t *testing.T) {
	s := newSnap()

	s.set("host_elane_status_l", dbus.MakeVariant([]int32{0, 0, 9, 500}))
	if got := s.field("host-elane-status-l"); got != "9" {
		t.Fatalf("int32 数组: 期望 9，得到 %q", got)
	}

	s.set("host_elane_line_l", dbus.MakeVariant([]float64{0, 0, 15, 493960532}))
	if got := s.field("host-elane-line-l"); got != "15" {
		t.Fatalf("float64 数组: 期望 15，得到 %q", got)
	}

	s.set("host_elane_param_l", dbus.MakeVariant([]interface{}{int32(0), int32(0), 1.5, int64(500)}))
	if got := s.field("host-elane-param-l"); got != "1.5" {
		t.Fatalf("interface 数组: 期望 1.5，得到 %q", got)
	}

	// 负值也要正确
	s.set("host_elane_order_param_1", dbus.MakeVariant([]float64{0, 0, -0.0957, 500}))
	if got := s.field("host-elane-order-param-1"); got != "-0.0957" {
		t.Fatalf("负值数组: 期望 -0.0957，得到 %q", got)
	}
}

// 标量仍按原样输出（车速这类可能就是裸值）
func TestValStrScalar(t *testing.T) {
	s := newSnap()
	s.set("host_vcu_raw_car_speed", dbus.MakeVariant(float64(60.5)))
	if got := s.field("host-vcu-raw-car-speed"); got != "60.5" {
		t.Fatalf("标量: 期望 60.5，得到 %q", got)
	}
}

// 目标车字段是嵌套四元组，必须取出里面那个 5 元数组。
// 实测 host_vehicle_1_sd_info = (0, 0, [2.0, 1.0, -9.0, 10.5, -0.6], int64 ts)
func TestSlotNested(t *testing.T) {
	s := newSnap()

	// 有目标：type=2, 纵向 10.5 m, 横向 -0.6 m
	s.set("host_vehicle_1_sd_info", dbus.MakeVariant([]interface{}{
		int32(0), int32(0),
		[]float64{2.0, 1.0, -9.0, 10.5, -0.6},
		int64(2337770218948),
	}))
	if got := s.slot(1); got != "2,0,10.5,-0.6,0" {
		t.Fatalf("V1: 期望 2,0,10.5,-0.6,0，得到 %q", got)
	}
	if got := s.triple(1); got != "2,10.5,-0.6" {
		t.Fatalf("S1: 期望 2,10.5,-0.6，得到 %q", got)
	}

	// 无目标：内部数组全 0 → 哨兵
	s.set("host_vehicle_2_sd_info", dbus.MakeVariant([]interface{}{
		int32(0), int32(0),
		[]float64{0.0, 1.0, 0.0, 0.0, 0.0},
		int64(2234300316603),
	}))
	if got := s.slot(2); got != "0,0,-60,-8.0,-128" {
		t.Fatalf("V2 无目标: 期望哨兵，得到 %q", got)
	}

	// 属性名两种写法都要能查到
	s.set("host-vehicle-3-sd-info", dbus.MakeVariant([]interface{}{
		int32(0), int32(0),
		[]float64{4.0, 1.0, -20.0, 35.2, 3.1},
		int64(7530929005),
	}))
	if got := s.slot(3); got != "4,0,35.2,3.1,0" {
		t.Fatalf("V3 连字符 key: 期望 4,0,35.2,3.1,0，得到 %q", got)
	}
}

// 嵌套层用 []dbus.Variant 表示时也要能取到
func TestSlotVariantNested(t *testing.T) {
	s := newSnap()
	inner := []dbus.Variant{
		dbus.MakeVariant(2.0), dbus.MakeVariant(1.0), dbus.MakeVariant(-9.0),
		dbus.MakeVariant(10.5), dbus.MakeVariant(-0.6),
	}
	s.set("host_vehicle_1_sd_info", dbus.MakeVariant([]interface{}{
		int32(0), int32(0), inner, int64(1),
	}))
	if got := s.slot(1); got != "2,0,10.5,-0.6,0" {
		t.Fatalf("Variant 嵌套: 期望 2,0,10.5,-0.6,0，得到 %q", got)
	}
}

// isKey 是"要不要组帧"的闸门，两种写法都得放行。
func TestIsKeyBothForms(t *testing.T) {
	cases := map[string]bool{
		"host_elane_status_l":      true,
		"host-elane-status-l":      true,
		"host_vcu_raw_car_speed":   true,
		"host-vehicle-1-sd-info":   true,
		"host_vehicle_1_sd_info":   true,
		"host_lane_cone_1_info":    true,
		"host-door-fl":             false,
		"host_ac_temperature":      false,
	}
	for k, want := range cases {
		if got := isKey(k); got != want {
			t.Errorf("isKey(%q) = %v，期望 %v", k, got, want)
		}
	}
}

// 快照里 317 个属性混着下划线和连字符时，查询不能串。
func TestSnapMixed(t *testing.T) {
	s := newSnap()
	s.set("host_elane_param_ll", dbus.MakeVariant(float64(0.4)))
	s.set("host-elane-param-rr", dbus.MakeVariant(float64(-0.4)))
	if got := s.field("host-elane-param-ll"); got != "0.4" {
		t.Fatalf("LP.ll 期望 0.4，得到 %q", got)
	}
	if got := s.field("host_elane_param_rr"); got != "-0.4" {
		t.Fatalf("LP.rr 期望 -0.4，得到 %q", got)
	}
}

// 浮点残留归零与长尾收敛
func TestValStrFloatNoise(t *testing.T) {
	s := newSnap()
	s.set("host_elane_order_param_1", dbus.MakeVariant([]float64{0, 0, 5.551115123125783e-17, 1}))
	if got := s.field("host-elane-order-param-1"); got != "0" {
		t.Fatalf("浮点残留应归 0，得到 %q", got)
	}
	s.set("host_elane_order_param_2", dbus.MakeVariant([]float64{0, 0, -0.09570999999999996, 1}))
	if got := s.field("host-elane-order-param-2"); got != "-0.09571" {
		t.Fatalf("长尾应收敛为 -0.09571，得到 %q", got)
	}
	// 1e-7 量级的 c3 不能被削掉
	s.set("host_elane_order_param_3", dbus.MakeVariant([]float64{0, 0, 1.23e-7, 1}))
	if got := s.field("host-elane-order-param-3"); got != "0.000000123" {
		t.Fatalf("c3 量级应保留，得到 %q", got)
	}
	if got := num(-0.5999999999999996); got != "-0.6" {
		t.Fatalf("num: 期望 -0.6，得到 %q", got)
	}
}
