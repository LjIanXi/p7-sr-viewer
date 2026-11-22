#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""模拟仪表 FTP（同时支持 PASV 与 PORT），用于在本机端到端验证一键部署/还原。

只实现部署用到的命令：USER/PASS/TYPE/CWD/PWD/MKD/SIZE/DELE/STOR/RETR/PASV/PORT/SITE/QUIT。
真机仪表（vsftpd）默认走 PASV，所以 PASV 必须是主路径，PORT 只做兜底。
根目录指向一个临时目录，模拟 /data 下的 p7assist 结构。

用法：
  python tools/fake_ic_ftp.py --port 2221 --root /tmp/icroot
  python tools/fake_ic_ftp.py --port 0     # 随机端口，启动后打印
"""
import argparse
import os
import socket
import sys
import threading


class Session(threading.Thread):
    def __init__(self, conn, addr, root, log, no_pasv=False):
        threading.Thread.__init__(self, daemon=True)
        self.conn = conn
        self.addr = addr
        self.root = root
        self.log = log
        self.no_pasv = no_pasv
        self.cwd = ''
        self.dtype = 'A'
        self.data_addr = None
        self.pasv_sock = None
        self.rnfr = None

    # ---- 工具 ----
    def send(self, line):
        self.conn.sendall((line + '\r\n').encode('utf-8'))

    def resolve(self, path):
        p = path.lstrip('/')
        full = os.path.normpath(os.path.join(self.root, self.cwd, p))
        if not full.startswith(os.path.normpath(self.root)):
            return None
        return full

    def pump(self, sock, out):
        sock.settimeout(10)
        while True:
            try:
                b = sock.recv(8192)
            except socket.timeout:
                break
            if not b:
                break
            out(b)

    def open_data(self):
        """PASV 优先（服务端已监听），否则 PORT（服务端连客户端）"""
        if self.pasv_sock:
            s = self.pasv_sock
            self.pasv_sock = None
            try:
                s.settimeout(10)
                conn, _ = s.accept()
                conn.settimeout(10)
                return conn
            except OSError as e:
                self.log('pasv accept fail: %s' % e)
                return None
            finally:
                try:
                    s.close()
                except OSError:
                    pass
        if not self.data_addr:
            return None
        s = socket.socket()
        s.settimeout(10)
        try:
            s.connect(self.data_addr)
        except OSError as e:
            self.log('data connect fail %s: %s' % (self.data_addr, e))
            s.close()
            return None
        return s

    # ---- 主循环 ----
    def run(self):
        self.send('220 Fake IC FTP ready')
        buf = b''
        try:
            while True:
                b = self.conn.recv(4096)
                if not b:
                    break
                buf += b
                while b'\n' in buf:
                    raw, buf = buf.split(b'\n', 1)
                    line = raw.decode('utf-8', 'replace').rstrip('\r')
                    if not line:
                        continue
                    self.log('<- %s' % line)
                    if not self.handle(line):
                        return
        except OSError as e:
            self.log('session err %s' % e)
        finally:
            try:
                self.conn.close()
            except OSError:
                pass

    def handle(self, line):
        parts = line.split(' ', 1)
        cmd = parts[0].upper()
        arg = parts[1] if len(parts) > 1 else ''

        if cmd == 'USER':
            self.send('331 need password')
        elif cmd == 'PASS':
            self.send('230 logged in')
        elif cmd == 'TYPE':
            self.dtype = arg.upper()[:1] or 'A'
            self.send('200 type ' + self.dtype)
        elif cmd == 'SYST':
            self.send('215 UNIX Type: L8')
        elif cmd == 'PWD':
            self.send('257 "/%s"' % self.cwd)
        elif cmd == 'CWD':
            target = self.resolve(arg)
            if target and os.path.isdir(target):
                self.cwd = os.path.relpath(target, self.root).replace('\\', '/')
                if self.cwd == '.':
                    self.cwd = ''
                self.send('250 ok')
            else:
                self.send('550 no such dir')
        elif cmd == 'MKD':
            target = self.resolve(arg)
            if not target:
                self.send('550 bad path')
            else:
                try:
                    os.makedirs(target, exist_ok=True)
                    self.send('257 created')
                except OSError:
                    self.send('550 mkdir fail')
        elif cmd == 'PASV':
            if self.no_pasv:
                # 模拟「只支持主动模式」的固件：PASV 直接拒绝，逼客户端降级
                self.send('500 PASV not understood')
                return True
            if self.pasv_sock:
                try:
                    self.pasv_sock.close()
                except OSError:
                    pass
                self.pasv_sock = None
            try:
                s = socket.socket()
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                s.bind(('127.0.0.1', 0))
                s.listen(1)
                ip, port = s.getsockname()
                self.pasv_sock = s
                self.data_addr = None
                octets = ip.split('.')
                self.send('227 Entering Passive Mode (%s,%d,%d)'
                          % (','.join(octets), port // 256, port % 256))
            except OSError:
                self.send('425 cannot enter passive mode')
        elif cmd == 'PORT':
            try:
                n = [int(x) for x in arg.split(',')]
                ip = '.'.join(str(x) for x in n[:4])
                port = n[4] * 256 + n[5]
                self.data_addr = (ip, port)
                self.send('200 PORT ok')
            except Exception:
                self.send('501 bad PORT')
        elif cmd == 'SIZE':
            target = self.resolve(arg)
            if target and os.path.isfile(target):
                self.send('213 %d' % os.path.getsize(target))
            else:
                self.send('550 not found')
        elif cmd == 'DELE':
            target = self.resolve(arg)
            if target and os.path.isfile(target):
                os.remove(target)
                self.send('250 deleted')
            else:
                self.send('550 not found')
        elif cmd == 'STOR':
            target = self.resolve(arg)
            if not target:
                self.send('550 bad path')
                return True
            os.makedirs(os.path.dirname(target), exist_ok=True)
            if not self.data_addr and not self.pasv_sock:
                self.send('425 use PASV or PORT first')
                return True
            self.send('150 opening data')
            s = self.open_data()
            if not s:
                self.send('425 cannot open data')
                return True
            got = bytearray()
            try:
                self.pump(s, lambda b: got.extend(b))
            finally:
                s.close()
            with open(target, 'wb') as f:
                f.write(bytes(got))
            self.send('226 transfer complete')
        elif cmd == 'RETR':
            target = self.resolve(arg)
            if not target or not os.path.isfile(target):
                self.send('550 not found')
                return True
            if not self.data_addr and not self.pasv_sock:
                self.send('425 use PASV or PORT first')
                return True
            self.send('150 opening data')
            s = self.open_data()
            if not s:
                self.send('425 cannot open data')
                return True
            try:
                with open(target, 'rb') as f:
                    s.sendall(f.read())
            finally:
                s.close()
            self.send('226 transfer complete')
        elif cmd == 'SITE':
            # SITE CHMOD 755 path
            self.send('200 chmod ok')
        elif cmd == 'NOOP':
            self.send('200 ok')
        elif cmd == 'QUIT':
            self.send('221 bye')
            return False
        else:
            self.send('502 not implemented')
        return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--port', type=int, default=2221)
    ap.add_argument('--root', default='/tmp/icroot')
    ap.add_argument('--once', action='store_true', help='处理一个连接后退出')
    ap.add_argument('--no-pasv', action='store_true',
                    help='拒绝 PASV，只支持 PORT（用于验证客户端自动降级）')
    a = ap.parse_args()

    os.makedirs(a.root, exist_ok=True)
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(('127.0.0.1', a.port))
    srv.listen(4)
    print('LISTEN %d root=%s' % (srv.getsockname()[1], a.root), flush=True)

    def log(msg):
        print(msg, flush=True)

    while True:
        conn, addr = srv.accept()
        log('CONN from %s' % (addr,))
        Session(conn, addr, a.root, log, a.no_pasv).start()
        if a.once:
            threading.Event().wait(8)
            break


if __name__ == '__main__':
    main()
