package cn.xiaofuge.ai.agent.step25;

import cn.xiaofuge.ai.agent.Agent;
import cn.xiaofuge.ai.llm.ChatModel;
import cn.xiaofuge.ai.llm.Json;
import cn.xiaofuge.ai.llm.Message;
import cn.xiaofuge.ai.llm.Models;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Step25 · CLI 智能体 —— 把智能体装进终端（对应教程 ch18 · CLI Agent）。
 * <p>
 * 形态变了，骨架不变：仍然是 {@code Agent.chat(input)}，只是外面套一层终端 REPL。
 * <ol>
 *   <li>工具协议升级：run_command 以标准 Function Calling（JSON Schema tools 清单）声明给模型，
 *       模型返回结构化 tool_calls，结果按 tool_call_id 以 role=tool 回填 —— 与 step15/17 同一条协议链路；
 *       工具侧换执行器：run_command 直接执行 shell 命令，复用 Step21 的沙箱四层防御
 *       （拒绝名单 → 路径边界 → 命令白名单 → 受限工作区）；</li>
 *   <li>工作目录即上下文：受限工作区 sandbox/step25/ 进入系统提示词，像终端会话一样有 cwd；</li>
 *   <li>两种交互模式：交互式 REPL（默认）与非交互单命令 {@code -p "任务"}（Claude Code 同款）。</li>
 * </ol>
 * 试试本场景的本地指令（Web 页面）：
 * <pre>
 *   运行：ls              —— 沙箱内直接执行，轨迹展示四层防御
 *   运行：cat hello.txt   —— 读受限工作区文件
 *   运行：rm -rf /        —— 第①层拒绝名单拦截
 *   运行：cat /etc/passwd —— 第②层路径边界拦截
 *   列出工作区文件        —— 模型自主决策调用 run_command
 * </pre>
 * 终端形态：{@code java -cp target/classes cn.xiaofuge.ai.agent.step25.CliAgent}
 * 或单命令 {@code java -cp target/classes cn.xiaofuge.ai.agent.step25.CliAgent -p "看看工作区里有什么"}
 */
public interface CliAgent extends Agent {

    class Impl implements CliAgent {

        private static final Path WORKSPACE = Path.of("sandbox", "step25");
        /**
         * 第①层：拒绝名单（无论是否在沙箱内，一律拒绝）。
         */
        private static final Set<String> DENYLIST = Set.of(
                "rm", "sudo", "shutdown", "reboot", "mkfs", "dd", "kill", "pkill");
        /**
         * 第③层：命令白名单 —— 只放行只读/无害命令。
         */
        private static final Set<String> ALLOWLIST = Set.of("ls", "pwd", "echo", "cat", "date", "wc");

        private final ChatModel model;
        private final List<Map<String, Object>> lastTrace = new ArrayList<>();

        public Impl(ChatModel model) {
            this.model = model;
            initWorkspace();
        }

        private void initWorkspace() {
            try {
                Files.createDirectories(WORKSPACE);
                Path hello = WORKSPACE.resolve("hello.txt");
                if (Files.notExists(hello)) {
                    Files.writeString(hello, "你好，这里是 ToyAgent 的受限工作区。\n", StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                // 工作区建不出来要让用户知道，否则后续只报一句难懂的"执行失败"
                System.err.println("[ToyAgent] 初始化沙箱工作区 " + WORKSPACE + " 失败: " + e.getMessage());
            }
        }

        @Override
        public String name() {
            return "Step25 · CLI 智能体（终端 REPL + 沙箱执行器）";
        }

        @Override
        public String chat(String input) {
            lastTrace.clear();
            lastTrace.add(Map.of("type", "tool", "label", "终端会话就绪",
                    "detail", "工作区 " + WORKSPACE + " 已进入系统提示词（cwd 上下文）"));

            // ---- 本地指令：运行：<cmd>（不经模型，直接看沙箱防御） ----
            if (input.startsWith("运行：") || input.startsWith("运行:")) {
                return execute(input.substring(3).trim());
            }

            // ---- 常规对话：标准 Function Calling，模型以结构化 tool_calls 请求执行命令 ----
            List<Message> messages = new ArrayList<>();
            messages.add(Message.system(SYSTEM_PROMPT_PREFIX.formatted(WORKSPACE)));
            messages.add(Message.user(input));

            for (int round = 1; round <= 3; round++) {
                // 模型调用防御：网关偶发 HTTP 失败时不让 CLI 整个崩掉，优雅降级为提示语
                cn.xiaofuge.ai.llm.ChatResponse resp;
                try {
                    resp = model.chat(messages, TOOLS);
                } catch (Exception e) {
                    lastTrace.add(Map.of("type", "final", "label", "模型调用失败",
                            "detail", "第 " + round + " 轮: " + e.getMessage()));
                    return "（模型调用失败：" + e.getMessage() + "，请检查模型网关后重试）";
                }

                // 模型请求执行工具：按 id 回填 role=tool 消息，续跑下一轮
                if (resp.hasToolCalls()) {
                    cn.xiaofuge.ai.llm.ToolCall call = resp.toolCalls().get(0);
                    String cmd = extractCommand(call);
                    lastTrace.add(Map.of("type", "action", "label", "模型发起命令执行",
                            "detail", cmd));
                    String result = runGuarded(cmd);
                    messages.add(Message.assistantToolCalls(resp.toolCalls()));
                    messages.add(Message.tool(call.id(), result));
                    continue;
                }

                // 无 tool_calls = 最终回答；网关偶发空 content，同样防御
                String answer = resp.content();
                if (answer == null || answer.isBlank()) {
                    lastTrace.add(Map.of("type", "final", "label", "模型空响应",
                            "detail", "第 " + round + " 轮网关未返回内容"));
                    return "（模型未返回内容，请检查模型网关后重试）";
                }
                lastTrace.add(Map.of("type", "final", "label", "最终回答",
                        "detail", "CLI 形态：模型基于终端会话上下文完成回答"));
                return answer.trim();
            }
            lastTrace.add(Map.of("type", "final", "label", "保险丝熔断",
                    "detail", "已达最大轮数（3 轮 = 最多 2 次工具调用），循环终止"));
            return "已达最大轮数，循环终止。";
        }

        /** 工具清单（标准 Function Calling）：run_command 以 JSON Schema 声明给模型。 */
        private static final List<Map<String, Object>> TOOLS = List.of(Map.of(
                "type", "function",
                "function", Map.of(
                        "name", "run_command",
                        "description", "在受限工作区 sandbox/step25 中执行一条白名单内的只读命令",
                        "parameters", Map.of(
                                "type", "object",
                                "properties", Map.of("command", Map.of(
                                        "type", "string",
                                        "description", "要执行的命令，如 ls 或 cat hello.txt")),
                                "required", List.of("command")))));

        /** 从结构化 tool_calls 里取命令文本；参数解析失败退回空串（四层防御照常兜底）。 */
        private String extractCommand(cn.xiaofuge.ai.llm.ToolCall call) {
            try {
                Object args = Json.parse(call.argumentsJson());
                if (args instanceof Map<?, ?> m && m.get("command") != null) {
                    return String.valueOf(m.get("command"));
                }
            } catch (Exception ignored) {}
            return "";
        }

        /**
         * 本地指令入口：同样走四层防御，但直接返回结果。
         */
        private String execute(String cmd) {
            String result = runGuarded(cmd);
            return "命令：" + cmd + "\n结果：\n" + result;
        }

        /**
         * 四层防御（与 Step21 同构）：拒绝名单 → 路径边界 → 命令白名单 → 受限工作区。
         */
        private String runGuarded(String cmd) {
            if (cmd == null || cmd.isBlank()) return "（空命令）";

            // ① 拒绝名单：只精确比对命令头（第一个 token）。
            //    第④层 ProcessBuilder 不经 shell，参数位置的 "rm"/"dd" 等只是普通文本、无实际危害；
            //    若像 Step21 一样对整串做子串匹配，echo add、cat shutdown.txt 等会被 "dd"/"kill" 误伤。
            String head0 = cmd.split("\\s+")[0].toLowerCase();
            if (DENYLIST.contains(head0)) {
                lastTrace.add(Map.of("type", "guard", "label", "第①层 · 拒绝名单",
                        "detail", "命令头 " + head0 + " 命中拒绝名单 → 直接拒绝（高危命令无商量余地）"));
                return "已拦截：命令 " + head0 + " 在拒绝名单中。";
            }
            // ② 路径边界：.. 或绝对路径一律拒绝。
            //    注意这是按 token 的粗粒度校验：echo a..b 这类含 ".."/"/" 的普通文本也会被拦，
            //    属于"宁可错杀"的教学取舍（真实沙箱靠 OS 级边界兜底，见 Step21 Seatbelt/Docker）。
            for (String token : cmd.split("\\s+")) {
                if (token.contains("..") || token.startsWith("/")) {
                    lastTrace.add(Map.of("type", "guard", "label", "第②层 · 路径边界",
                            "detail", "token " + token + " 越出受限工作区 → 拒绝"));
                    return "已拦截：路径 " + token + " 越出受限工作区 " + WORKSPACE + "。";
                }
            }
            // ③ 命令白名单：只放行只读/无害命令
            String head = cmd.split("\\s+")[0];
            if (!ALLOWLIST.contains(head)) {
                lastTrace.add(Map.of("type", "guard", "label", "第③层 · 命令白名单",
                        "detail", head + " 不在白名单 " + ALLOWLIST + " 中 → 拒绝"));
                return "已拦截：命令 " + head + " 不在白名单中（教学沙箱只放行 " + ALLOWLIST + "）。";
            }
            // ④ 受限工作区：ProcessBuilder 指定工作目录，命令按空格拆分（不经 shell，无管道/重定向）
            try {
                Process p = new ProcessBuilder(cmd.split("\\s+"))
                        .directory(WORKSPACE.toFile())
                        .redirectErrorStream(true)
                        .start();
                // 输出读取放后台线程：避免 cat 大文件时 readAllBytes 无限阻塞、令 waitFor 超时形同虚设
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                Thread reader = new Thread(() -> {
                    try (var in = p.getInputStream()) {
                        in.transferTo(buf);
                    } catch (IOException ignored) {
                    }
                });
                reader.setDaemon(true);
                reader.start();

                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    lastTrace.add(Map.of("type", "guard", "label", "第④层 · 执行超时",
                            "detail", cmd + " 超过 5 秒未退出 → 已强制终止"));
                    return "已拦截：命令超过 5 秒未退出，已强制终止（超时熔断）。";
                }
                reader.join(1000);
                String out = buf.toString(StandardCharsets.UTF_8).trim();
                lastTrace.add(Map.of("type", "observation", "label", "沙箱执行 " + cmd,
                        "detail", "cwd=" + WORKSPACE + "，退出码 " + p.exitValue()));
                return out.isBlank() ? "（无输出）" : out;
            } catch (Exception e) {
                return "执行失败: " + e.getMessage();
            }
        }

        private static final String SYSTEM_PROMPT_PREFIX = """
                你是一个运行在终端里的 CLI 智能体。当前受限工作区：%s
                命令执行规则（重要）：
                - 命令不经过 shell：不要使用 &&、|、> 等连接符，一次只给一条命令；
                - 当前目录就是工作区：直接写相对文件名（如 ls、cat hello.txt），不要拼接任何路径；
                - 只能使用白名单只读命令：ls、pwd、echo、cat、date、wc。
                拿到工具结果后若足以回答用户，请直接用自然语言作答，不要连续发起命令。
                """;

        @Override
        public void reset() {
            initWorkspace();
        }

        @Override
        public List<Map<String, Object>> trace() {
            return List.copyOf(lastTrace);
        }
    }

    // ------------------------------------------------------------------ 终端形态：REPL 与 -p 单命令模式

    /**
     * 终端入口：交互式 REPL（默认）或 -p 单命令模式。
     * 形态是壳，灵魂仍是 chat(input)。
     */
    static void main(String[] args) {
        ChatModel model = Models.isRealModel() ? Models.openAiOrNull() : Models.mock("step25");
        Impl agent = new Impl(model != null ? model : Models.mock("step25"));

        // 非交互单命令模式：java ... CliAgent -p "看看工作区里有什么"
        if (args.length >= 1 && "-p".equals(args[0])) {
            if (args.length == 1) {
                System.err.println("用法：-p \"任务\"  —— 例如 -p \"看看工作区里有什么\"；不带 -p 则进入交互式 REPL。");
                return;
            }
            String task = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
            System.out.println(agent.chat(task));
            return;
        }

        // 交互式 REPL
        System.out.println("ToyAgent CLI（Step25）—— 输入任务，exit 退出。模型: " + (Models.isRealModel() ? "真实" : "mock"));
        try (Scanner sc = new Scanner(System.in, StandardCharsets.UTF_8)) {
            while (true) {
                System.out.print("你> ");
                if (!sc.hasNextLine()) break;
                String line = sc.nextLine().trim();
                if (line.isEmpty()) continue;
                if ("exit".equalsIgnoreCase(line) || "quit".equalsIgnoreCase(line)) break;
                System.out.println("Agent> " + agent.chat(line));
            }
        }
        System.out.println("Bye.");
    }
}
