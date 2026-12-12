#!/usr/bin/env python3
# 从 dsh-full-probe 的真实探针日志里抽取 fixture（不修改原始帧内容，只去掉 {t,dir} 信封）。
#
# 用法：python3 tools/make_fixtures.py [probe-frames.jsonl]
# 默认读 /root/workspace/dsh-full-probe/logs/frames-2026-12-05T03-13-04-475Z.jsonl
# 输出：test/fixtures/<scenario>/{in,out}.jsonl
#   in  = runtime → client（客户端读到的东西）
#   out = client → runtime（真实客户端发出的帧，用作期望值）
#
# 说明：帧是 DSH 0.2.2-rc.1 的真实协议帧；其中没有 API Key / token（已在 NOTICE 里声明）。
import json
import os
import sys

DEFAULT_SRC = "/root/workspace/dsh-full-probe/logs/frames-2026-12-05T03-13-04-475Z.jsonl"
APP = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIR = os.path.join(APP, "test", "fixtures")

# 源日志行号（1-based），按场景人工挑过：既能覆盖目标事件，又不把整段日志搬进来
SCENARIOS = {
    # initialize：真实 initialize 请求 + 成功回执（serverInfo）
    "initialize": {"in": [18], "out": [17]},
    # chat：session/query 请求、入队回执、session.status(running)、user/message、
    #       assistant/message("OK")、step/end、turn/end、session.status(idle)
    #       刻意不搬 system/message 与 request/context 大帧，fixture 只留对话语义
    "chat": {"in": [32, 33, 35, 38, 46, 47, 48, 49], "out": [30]},
    # approval：tool/call → approval/asked → approval/request → allowed-once 应答 → tool/result
    "approval": {"in": [62, 63, 65, 68], "out": [64]},
    # question：tool/call → user-question/ask → 真实应答(selected 继续) → tool/result
    "question": {"in": [86, 87, 89], "out": [88]},
    # errors：8 个真实错误路径（未初始化、空输入、未知方法、未知 provider 等）
    "errors": {"in": [2, 4, 6, 8, 10, 12, 14, 16], "out": [1, 3, 5, 7, 9, 11, 13, 15]},
    # shutdown：真实 shutdown 请求与回执
    "shutdown": {"in": [99], "out": [98]},
}


def load_frames(path):
    frames = []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            rec = json.loads(line)
            frames.append((rec.get("dir"), rec.get("frame")))
    return frames


def main():
    src = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_SRC
    if not os.path.isfile(src):
        print("找不到探针日志：%s" % src)
        print("fixtures 已随包提交，可不必重新生成。")
        return 1
    frames = load_frames(src)
    os.makedirs(OUT_DIR, exist_ok=True)
    total = 0
    for name, sel in SCENARIOS.items():
        target = os.path.join(OUT_DIR, name)
        os.makedirs(target, exist_ok=True)
        for side in ("in", "out"):
            lines = []
            for idx in sel[side]:
                direction, frame = frames[idx - 1]
                if direction != ("in" if side == "in" else "out"):
                    raise SystemExit("行 %d 方向不符：期望 %s，实际 %s" % (idx, side, direction))
                lines.append(json.dumps(frame, ensure_ascii=False, separators=(",", ":")))
            path = os.path.join(target, "%s.jsonl" % side)
            with open(path, "w", encoding="utf-8") as fh:
                fh.write("\n".join(lines) + "\n")
            total += len(lines)
    print("ok：%d 个场景，共 %d 帧 → %s" % (len(SCENARIOS), total, OUT_DIR))
    return 0


if __name__ == "__main__":
    sys.exit(main())
