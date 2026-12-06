// 从探针日志抽取到的真实协议帧（fixture），用于离线回放测试。
//
// 来源：dsh-full-probe 的 `dsh --profile sdk` 探针运行（DSH 0.2.2-rc.1 · Node 24.22.1）
// 日志：dsh-full-probe/logs/frames-2026-12-05T03-13-04-475Z.jsonl
//       sha256 6e56419c51e4b371df506ad80f65be282fb3354baebc997ab56325c72738c849
//
// 帧内容未修改，只去掉了探针的 {t, dir} 信封；in = runtime→client，out = client→runtime。
// 已人工检查不含 API Key / token；只保留对话语义相关帧，system/message 与 request/context
// 这类大帧没有搬进来。
//
// 重新生成（可选，需要探针日志）：
//   python3 tools/make_fixtures.py [frames.jsonl]
//
// 场景与源日志行号（1-based）：
//   initialize  in: 18        out: 17         initialize 请求 + 成功回执(serverInfo)
//   chat        in: 32,33,35,38,46,47,48,49
//               out: 30                       session/query、入队回执、user/message、
//                                             assistant/message("OK")、step/end、turn/end、
//                                             session.status(running/idle)
//   approval    in: 62,63,65,68   out: 64      approval/asked → approval/request → allowed-once → tool/result
//   question    in: 86,87,89      out: 88      user-question/ask → selected ["继续"] → tool/result
//   errors      in: 2,4,6,8,10,12,14,16
//               out: 1,3,5,7,9,11,13,15       8 条真实错误路径（未初始化/空输入/未知方法/未知 provider 等）
//   shutdown    in: 99            out: 98      shutdown 请求与空回执
//
// 这些文件由 TestSupport.loadLines/loadFrames 读取；不要手改帧内容，需要新场景就改
// tools/make_fixtures.py 的行号选择。
