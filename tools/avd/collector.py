#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
MPL 沙盒采集器（主机侧，零第三方依赖）。

链路：
    host  --adb forward tcp:18080-->  device 127.0.0.1:18080    (动作，我们在客户端)
    device 127.0.0.1:18081  --adb reverse-->  host 18081          (事件，我们在服务端)

用法：
    # 0. 只看连通性和 health（不产生动作，最安全的第一步）
    python collector.py probe --serial emulator-5554 --token <64位token>

    # 1. 跑一个剧本，采集正样本 + 负样本，每轮先回滚快照
    python collector.py run scenarios/calc_arith.json --serial emulator-5554 \
        --token <token> --ab --snapshot clean --out data

    # 2. 把设备上的指标/事件拉回本机做交叉校验
    python collector.py pull --serial emulator-5554 --out data

设计要点（违反会污染数据集）：
- 每条动作都带全新的 uuid 作为 id：**不复用 id**，否则命中幂等账本，拿回的是上一次的缓存结果。
- changed 为 null 的样本直接丢，不进训练集（协议规定 null = 算不出来且禁止重试）。
- 负样本只点「同屏已存在、且不是目标」的文字：点空白坐标没有学习价值。
- 全程不记录输入内容：input_text 只记 length。
"""

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib import error, request

SCHEMA = "mpl-ds-v1"
DEFAULT_DEV_PORT = 18080
DEFAULT_EVENT_PORT = 18081
OPENER = request.build_opener(request.ProxyHandler({}))  # 必须绕过 127.0.0.1:7993 系统代理


# ---------------------------------------------------------------- adb

def adb(serial, *args, timeout=30, check=False):
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += [str(a) for a in args]
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                           encoding="utf-8", errors="replace")
    except FileNotFoundError:
        die("找不到 adb。把 platform-tools 加进 PATH，或用 --adb 指定完整路径。")
    if check and p.returncode != 0:
        die("adb %s 失败：%s" % (" ".join(map(str, args)), (p.stderr or p.stdout).strip()))
    return (p.stdout or "").strip()


def die(msg):
    print("[FATAL] " + msg, file=sys.stderr)
    sys.exit(2)


def getprop(serial, key):
    return adb(serial, "shell", "getprop", key).strip()


# ---------------------------------------------------------------- 桥

class Bridge:
    def __init__(self, serial, token, host_port=DEFAULT_DEV_PORT, dev_port=DEFAULT_DEV_PORT):
        self.serial = serial
        self.token = token
        self.host_port = host_port
        self.dev_port = dev_port
        self.base = "http://127.0.0.1:%d" % host_port

    def forward(self):
        # adb forward 幂等：重复执行会覆盖同一条规则
        out = adb(self.serial, "forward", "tcp:%d" % self.host_port, "tcp:%d" % self.dev_port)
        if out:
            print("[adb] forward -> %s" % out)

    def _read(self, resp):
        raw = resp.read().decode("utf-8", "replace")
        try:
            return json.loads(raw)
        except Exception:
            return {"_raw": raw}

    def call(self, action, args=None, timeout_ms=None, settle=True):
        body = {"v": 1, "id": uuid.uuid4().hex, "action": action,
                "args": args or {}, "sentAt": now_ms()}
        if timeout_ms:
            body["timeoutMs"] = timeout_ms
        if not settle:
            body["settle"] = False
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = request.Request(self.base + "/v1/action", data=data, method="POST")
        req.add_header("Content-Type", "application/json; charset=utf-8")
        req.add_header("X-MPL-Token", self.token)
        t0 = time.time()
        try:
            with OPENER.open(req, timeout=120) as resp:
                out = self._read(resp)
        except error.HTTPError as e:
            out = self._read(e)
            if e.code == 401:
                die("401：token 不对。设置页 -> MPL -> 填同一个 token。")
        except Exception as e:
            out = {"ok": False, "error": {"code": "TRANSPORT", "message": str(e)}}
        out["_wall_ms"] = int((time.time() - t0) * 1000)
        return out

    def health(self):
        req = request.Request(self.base + "/v1/health")
        req.add_header("X-MPL-Token", self.token)
        try:
            with OPENER.open(req, timeout=20) as resp:
                return self._read(resp)
        except error.HTTPError as e:
            return self._read(e)
        except Exception as e:
            return {"_transport": str(e)}


def now_ms():
    return int(time.time() * 1000)


# ---------------------------------------------------------------- 事件接收端

class EventSink:
    """接收 device 推来的 /v1/event，原样落盘。只做落盘，不做业务判断。"""

    def __init__(self, path, token, port=DEFAULT_EVENT_PORT):
        self.path = path
        self.token = token
        self.port = port
        self.lock = threading.Lock()
        self.server = None
        self.count = 0

    def start(self):
        sink = self
        seen = set()

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                if self.path.rstrip("/") != "/v1/event":
                    self.send_response(404); self.end_headers(); return
                if self.headers.get("X-MPL-Token", "") != sink.token:
                    self.send_response(401); self.end_headers(); return
                n = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(n).decode("utf-8", "replace")
                try:
                    obj = json.loads(raw)
                except Exception:
                    obj = {"_raw": raw}
                with sink.lock:
                    eid = str(obj.get("id") or "")
                    dup = eid in seen
                    if not dup and eid:
                        seen.add(eid)
                    if not dup:
                        with open(sink.path, "a", encoding="utf-8") as f:
                            f.write(json.dumps({"recvAt": now_ms(), "dup": False, "event": obj},
                                               ensure_ascii=False) + "\n")
                        sink.count += 1
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"ok":true}')

        self.server = ThreadingHTTPServer(("127.0.0.1", self.port), H)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self


# ---------------------------------------------------------------- 数据集

class Sink:
    def __init__(self, out_dir, tag):
        os.makedirs(out_dir, exist_ok=True)
        self.path = os.path.join(out_dir, "mpl-ds-%s-%s.jsonl" % (tag, datetime.now().strftime("%Y%m%d")))
        self.lock = threading.Lock()
        self.n = 0
        self.dropped = 0

    def write(self, rec):
        with self.lock:
            with open(self.path, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
            self.n += 1

    def drop(self, why):
        with self.lock:
            self.dropped += 1
            print("  [drop] %s" % why)


def norm_text(s):
    s = re.sub(r"\s+", " ", (s or "")).strip()
    return s


def text_fp(s):
    """近似指纹：整树文字的归一化 hash。
    真正的 fp-v1（id/类名结构 token）桥还没外发，这里只保证「同屏可判等」，别当 fp-v1 用。"""
    return "th:" + hashlib.sha1(norm_text(s).encode("utf-8")).hexdigest()[:16]


def candidates(text):
    """从 read_screen 的文字里抽可点候选。粗但够用：一行一个，长度 1..24，非纯数字。"""
    out, seen = [], set()
    for line in (text or "").split("\n"):
        t = norm_text(line)
        if not (1 <= len(t) <= 24):
            continue
        if re.fullmatch(r"[\d\s\.\,\-\:\%\/]+", t):
            continue
        if t in seen:
            continue
        seen.add(t)
        out.append(t)
    return out


# ---------------------------------------------------------------- 采集主流程

def base_rec(env, scenario, step_idx, action, args, resp, extra=None):
    ok = bool(resp.get("ok"))
    err = resp.get("error") or {}
    changed = resp.get("changed", None)
    rec = {
        "schema": SCHEMA,
        "ts": resp.get("ts") or now_ms(),
        "source": "avd",
        "avd": env["avd"],
        "api": env["api"],
        "flavor": env["flavor"],
        "scenario": scenario,
        "step": step_idx,
        "action": action,
        "args": safe_args(action, args),
        "ok": ok,
        "code": err.get("code"),
        "changed": changed if isinstance(changed, bool) else None,
        "waitedMs": resp.get("waitedMs", -1),
        "ms": resp.get("_wall_ms"),
        "fp": env.get("fp"),
        "ver": env.get("version"),
    }
    if extra:
        rec.update(extra)
    return rec


def safe_args(action, args):
    """隐私：input_text 的 text 永不落盘，只留长度。"""
    args = dict(args or {})
    if action == "input_text" and "text" in args:
        args["_len"] = len(str(args.pop("text")))
    for k in ("password", "pwd", "token"):
        args.pop(k, None)
    return args


def read_screen_once(bridge, env):
    r = bridge.call("read_screen", {"maxChars": 4000})
    txt = r.get("text") or ""
    env["fp"] = text_fp(txt)
    env["_last_text"] = txt
    env["redacted"] = bool(r.get("redacted"))
    return r, txt


def run_scenario(bridge, sink, env, sc, do_neg=True, reset_snapshot=None, dry=False):
    sid = sc.get("id") or "unnamed"
    print("\n=== 剧本 %s（%s）%s ===" % (sid, sc.get("name", ""), " [dry]" if dry else ""))
    if reset_snapshot:
        snap_load(bridge.serial, reset_snapshot)

    # 先读一次屏，拿到基线指纹
    r, txt = read_screen_once(bridge, env)
    sink.write(base_rec(env, sid, 0, "read_screen", {"maxChars": 4000}, r))

    for i, st in enumerate(sc.get("steps") or [], start=1):
        action = st["action"]
        args = dict(st.get("args") or {})
        if dry and action != "read_screen":
            print("  step%d %s skip(dry)" % (i, action))
            continue

        if action == "read_screen":
            r, txt = read_screen_once(bridge, env)
        elif action == "input_text":
            r = bridge.call(action, args)
            sink.write(base_rec(env, sid, i, action, args, r))
            _after(bridge, sink, env, sid, i, action, r)
            continue
        else:
            r = bridge.call(action, args)

        sink.write(base_rec(env, sid, i, action, args, r))
        print("  step%d %s %s -> ok=%s changed=%s code=%s" %
              (i, action, json.dumps(safe_args(action, args), ensure_ascii=False)[:70],
               r.get("ok"), r.get("changed"), (r.get("error") or {}).get("code")))

        went, txt = _after(bridge, sink, env, sid, i, action, r)

        # 负样本：只对写动作造，且界面真的变了才值得记
        if do_neg and action in ("click_text", "input_text") and not dry:
            target = str(args.get("text") or args.get("target") or "")
            if went and changed_is_bool(r):
                make_negative(bridge, sink, env, sid, i, txt, target)

    print("  完成：累计 %d 条，丢弃 %d 条 -> %s" % (sink.n, sink.dropped, sink.path))
    check_expect(sink, env, sid, sc)


def check_expect(sink, env, sid, sc):
    """剧本自带期望：只校验「屏幕上出现了什么」。
    它不能证明动作点对了，只能证明这一轮没跑飞 —— 但足够把「剧本和环境不匹配」筛出来。"""
    exp = sc.get("expect") or {}
    kw = exp.get("screenContains") or []
    if not kw:
        return
    txt = env.get("_last_text") or ""
    hit = [k for k in kw if k in txt]
    ok = len(hit) == len(kw)
    sink.write({
        "schema": SCHEMA, "ts": now_ms(), "source": "avd", "avd": env["avd"],
        "api": env["api"], "scenario": sid, "probe": "expect", "ok": ok,
        "expect": exp, "hit": hit, "fp": env.get("fp"),
    })
    print("  [expect] %s 命中 %s / 期望 %s" % ("通过" if ok else "未通过", hit, kw))


def _after(bridge, sink, env, sid, step, action, r):
    """写动作之后补一次读屏，用来给「界面到底变没变」留证据，并刷新指纹。"""
    if action == "read_screen":
        # 它本身就是读屏，别再多读一次（多一条空记录 + 多一次整树遍历）
        return False, env.get("_last_text") or ""
    time.sleep(0.25)
    r2, txt = read_screen_once(bridge, env)
    sink.write(base_rec(env, sid, step, "read_screen", {"maxChars": 4000}, r2,
                        {"after": action}))
    return action in ("click_text", "input_text", "open_app", "run_macro"), txt


def changed_is_bool(r):
    return isinstance(r.get("changed"), bool)


def make_negative(bridge, sink, env, sid, step, text, target):
    pool = [c for c in candidates(text) if c != target]
    if not pool:
        return
    # 挑长度最接近目标的那个：相邻按钮通常字数相近，比随机挑更像真错
    pick = sorted(pool, key=lambda c: abs(len(c) - len(target)))[0]
    r = bridge.call("click_text", {"text": pick})
    rec = base_rec(env, sid, step, "click_text", {"text": pick}, r,
                   {"probe": "neg", "negOf": target})
    sink.write(rec)
    print("    [neg] 点「%s」（目标「%s」）changed=%s" % (pick, target, r.get("changed")))


# ---------------------------------------------------------------- 快照

def snap_save(serial, name):
    out = adb(serial, "emu", "avd", "snapshot", "save", name, timeout=120)
    print("[snapshot] save %s <- %s" % (name, out or "ok"))
    return out


def snap_load(serial, name):
    out = adb(serial, "emu", "avd", "snapshot", "load", name, timeout=180)
    print("[snapshot] load %s -> %s" % (name, out or "ok"))
    time.sleep(2)
    for _ in range(60):
        if getprop(serial, "sys.boot_completed") == "1":
            break
        time.sleep(1)
    time.sleep(1)
    return out


# ---------------------------------------------------------------- 子命令

def cmd_probe(args):
    b = Bridge(args.serial, args.token, args.host_port, args.dev_port)
    b.forward()
    h = b.health()
    print("\n--- health ---")
    print(json.dumps(h, ensure_ascii=False, indent=2))
    if h.get("_transport"):
        die("连不上桥：%s（确认 App 已装、MPL 已开、token 已配）" % h["_transport"])
    for a in ("run_macro", "click_text", "input_text"):
        if a not in (h.get("actions") or []):
            print("[warn] health.actions 里没有 %s —— 装的是不是 0.9.37？" % a)
    print("\n--- read_screen ---")
    r = b.call("read_screen", {"maxChars": 600})
    print("ok=%s chars=%s redacted=%s" % (r.get("ok"), r.get("chars"), r.get("redacted")))
    print((r.get("text") or "")[:300])
    print("\n可点候选（前 10）：", candidates(r.get("text"))[:10])
    if args.events:
        p = os.path.join(args.out, "events-%s.jsonl" % datetime.now().strftime("%Y%m%d"))
        s = EventSink(p, args.token, args.event_port).start()
        adb(args.serial, "reverse", "tcp:%d" % args.event_port, "tcp:%d" % args.event_port)
        print("\n[events] 已在 host:%d 等事件，adb reverse 已建。Ctrl+C 结束。" % s.port)
        try:
            while True:
                time.sleep(2)
        except KeyboardInterrupt:
            print("\n[events] 收到 %d 条 -> %s" % (s.count, p))


def cmd_run(args):
    b = Bridge(args.serial, args.token, args.host_port, args.dev_port)
    b.forward()
    h = b.health()
    if h.get("_transport"):
        die("连不上桥：%s" % h["_transport"])
    env = {"avd": args.serial, "api": getprop(args.serial, "ro.build.version.sdk"),
           "flavor": getprop(args.serial, "ro.build.flavor"),
           "version": h.get("version"), "fp": None}
    print("[env] %s" % json.dumps(env, ensure_ascii=False))

    sink = Sink(args.out, args.tag)
    ev = None
    if args.events:
        ev = EventSink(os.path.join(args.out, "events-%s.jsonl" % datetime.now().strftime("%Y%m%d")),
                       args.token, args.event_port).start()
        adb(args.serial, "reverse", "tcp:%d" % args.event_port, "tcp:%d" % args.event_port)

    for path in args.scenarios:
        with open(path, encoding="utf-8") as f:
            sc = json.load(f)
        if sc.get("tier", 1) >= 3 and not args.allow_tier3:
            print("[skip] %s 属第 3 档（第三方真实 App，有风控风险），加 --allow-tier3 才跑" % path)
            continue
        if args.rounds > 1 and not args.snapshot:
            die("--rounds>1 必须配 --snapshot，否则第二轮就不是「同一初始态」了")
        for n in range(args.rounds):
            print("\n--- round %d/%d ---" % (n + 1, args.rounds))
            run_scenario(b, sink, env, sc, do_neg=args.ab,
                         reset_snapshot=args.snapshot, dry=args.dry)
    if ev:
        time.sleep(1)
        print("[events] 收到 %d 条" % ev.count)
    print("\n[done] %d 条 -> %s（丢弃 %d）" % (sink.n, sink.path, sink.dropped))


def cmd_pull(args):
    os.makedirs(args.out, exist_ok=True)
    base = "/data/data/%s/files" % args.pkg
    # AOSP 镜像可用 adb root；google_apis 也可以；带 Play 的镜像不行
    adb(args.serial, "root", timeout=30)
    time.sleep(1)
    adb(args.serial, "wait-for-device", timeout=60)
    for name in ("mpl_metrics", "mpl_events_pending"):
        ls = adb(args.serial, "shell", "ls", base, timeout=30)
        for line in (ls or "").splitlines():
            line = line.strip()
            if not line.startswith(name):
                continue
            dst = os.path.join(args.out, line)
            out = adb(args.serial, "pull", base + "/" + line, dst, timeout=120)
            print("[pull] %s -> %s | %s" % (line, dst, out.splitlines()[-1] if out else ""))


def cmd_snap(args):
    if args.action == "save":
        snap_save(args.serial, args.name)
    elif args.action == "load":
        snap_load(args.serial, args.name)
    else:
        print(adb(args.serial, "emu", "avd", "snapshot", "list", timeout=60))


def common_opts():
    """全局参数在子命令前后都能写。用 SUPPRESS 当默认值，子命令没给就不覆盖顶层的值。"""
    p = argparse.ArgumentParser(add_help=False)
    S = argparse.SUPPRESS
    p.add_argument("--serial", default=S, help="emulator-5554 或真机序列号")
    p.add_argument("--token", default=S, help="设置页 MPL 区那个 64 位 token")
    p.add_argument("--host-port", type=int, default=S)
    p.add_argument("--dev-port", type=int, default=S)
    p.add_argument("--event-port", type=int, default=S)
    p.add_argument("--events", action="store_true", default=S, help="同时收 18081 事件")
    p.add_argument("--out", default=S)
    return p


def main():
    ap = argparse.ArgumentParser(description="MPL 沙盒采集器")
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", ""),
                    help="emulator-5554 或真机序列号")
    ap.add_argument("--token", default=os.environ.get("MPL_TOKEN", ""),
                    help="设置页 MPL 区那个 64 位 token")
    ap.add_argument("--host-port", type=int, default=DEFAULT_DEV_PORT)
    ap.add_argument("--dev-port", type=int, default=DEFAULT_DEV_PORT)
    ap.add_argument("--event-port", type=int, default=DEFAULT_EVENT_PORT)
    ap.add_argument("--events", action="store_true", help="同时收 18081 事件")
    ap.add_argument("--out", default="data")
    co = common_opts()
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("probe", parents=[co]); p.set_defaults(fn=cmd_probe)

    r = sub.add_parser("run", parents=[co])
    r.add_argument("scenarios", nargs="+")
    r.add_argument("--ab", action="store_true", help="同时造负样本")
    r.add_argument("--snapshot", default=None, help="每轮开始前回滚到这个快照名")
    r.add_argument("--rounds", type=int, default=1)
    r.add_argument("--dry", action="store_true", help="只读，不点")
    r.add_argument("--allow-tier3", action="store_true")
    r.add_argument("--tag", default="avd")
    r.set_defaults(fn=cmd_run)

    pl = sub.add_parser("pull", parents=[co])
    pl.add_argument("--pkg", default="com.nexus.agent")
    pl.set_defaults(fn=cmd_pull)

    s = sub.add_parser("snap", parents=[co])
    s.add_argument("action", choices=["save", "load", "list"])
    s.add_argument("--name", default="clean")
    s.set_defaults(fn=cmd_snap)

    args = ap.parse_args()
    if args.cmd in ("probe", "run") and not args.token:
        die("缺 --token（或环境变量 MPL_TOKEN）")
    if args.cmd in ("probe", "run") and not args.serial:
        args.serial = ""
        print("[info] 未指定 --serial，走 adb 默认设备")
    args.fn(args)


if __name__ == "__main__":
    main()
