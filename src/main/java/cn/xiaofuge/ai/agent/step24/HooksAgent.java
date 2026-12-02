package cn.xiaofuge.ai.agent.step24;

import cn.xiaofuge.ai.agent.Agent;
import cn.xiaofuge.ai.llm.ChatModel;
import cn.xiaofuge.ai.llm.ChatResponse;
import cn.xiaofuge.ai.llm.Json;
import cn.xiaofuge.ai.llm.Message;
import cn.xiaofuge.ai.llm.ToolCall;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Step24 · Hooks 钩子体系 —— 挂在工具调用生命周期上的「插件化拦截点」
 * （对应 deepseek-harness-java 的 HookService / HookMatcher / HookOutputMerger）。
 * <p>
 * 工具走<b>标准 Function Calling</b>：模型在 tools 清单里看到 query_user / send_sms，
 * 发起结构化 tool_calls；宿主在「调用 → 执行 → 回填」之间插入钩子管线：
 * <ol>
 *   <li><b>before</b>：工具执行前 —— 可<strong>拦截</strong>（DENY）或<strong>改写参数</strong>；</li>
 *   <li><b>after</b>：工具执行后 —— 可<strong>改写输出</strong>（脱敏）或<strong>拦截</strong>（DENY）。</li>
 * </ol>
 * 管线的最终输出（脱敏后的结果，或拦截文案）以 role=tool 回填 ——
 * <b>模型只能看到钩子加工后的世界</b>：脱敏钩子连模型一起管住，拦截文案回灌让模型自行调整。
 * <p>
 * 三个要素：{@link Hook}（钩子本体）+ 匹配规则（挂在哪类工具上，即 HookMatcher）+
 * 输出合并（多个 after 钩子按注册顺序依次加工，即 HookOutputMerger）。
 * <p>
 * 关键设计思想：<b>横切逻辑与工具解耦</b> —— 审计、脱敏、风控都不写进工具代码，
 * 挂钩即生效，摘钩即消失；工具作者与模型对此无感知。
 * <p>
 * 试试本场景的对话（自然语言即可，工具由模型通过 Function Calling 发起）：
 * <pre>
 *   查一下张三的资料                      —— after 脱敏钩子把手机号/邮箱打码
 *   给 13812345678 发短信：密码是123456   —— before 风控钩子直接拦截
 *   钩子：关 → 再查一次张三               —— 摘掉钩子，明文裸奔，对比出钩子的价值
 *   钩子：开                              —— 挂回钩子
 *   审计日志                              —— before 审计钩子记下的每一次调用（落库已脱敏）
 * </pre>
 */
public interface HooksAgent extends Agent {

    /**
     * 钩子本体：name 标识、phase 挂载点（before/after）、match 匹配的工具名（* = 全部）。
     * handler 返回 null = 不干预；返回 "DENY:原因" = 拦截（before/after 皆可）；否则用返回值替换原内容。
     */
    record Hook(String name, String phase, List<String> match, Handler handler) {
        @FunctionalInterface
        interface Handler {
            String apply(String tool, String payload);
        }
    }

    class Impl implements HooksAgent {

        /** 循环保险丝：防失控的确定性上限（同 ToyHarness MAX_STEPS / step20 语义）。 */
        private static final int MAX_STEPS = 8;

        /** 脱敏正则统一静态编译，避免每次调用重复 compile。 */
        private static final Pattern PHONE = Pattern.compile("(1[3-9])\\d{9}");
        private static final Pattern EMAIL = Pattern.compile("([\\w.]+)@([\\w.]+)");
        private static final Pattern SECRET = Pattern.compile("(密码|验证码)[是为：:]?\\s*[^\"\\s，。]+");
        private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss");

        private final ChatModel model;
        /** 会话历史：跨回合累积（system 每次在 request() 现拼，不入 history）。 */
        private final List<Message> history = new ArrayList<>();
        /** 本回合轨迹（教学演示按单线程模型设计，各集合不做同步）。 */
        private final List<Map<String, Object>> lastTrace = new ArrayList<>();
        /** before 审计钩子的落点：生产中是审计库 / SIEM（落库前必须脱敏），教学中是内存列表。 */
        private final List<String> auditLog = new ArrayList<>();
        private final List<Hook> hooks = new ArrayList<>();
        private volatile boolean enabled = true;

        public Impl(ChatModel model) {
            this.model = model;
            installDefaultHooks();
        }

        /** 出厂自带三条钩子：审计（before/全部）、风控（before/发短信）、脱敏（after/全部）。 */
        private void installDefaultHooks() {
            hooks.add(new Hook("审计", "before", List.of("*"), (tool, payload) -> {
                // 审计只记录不干预；但落库内容本身要脱敏 —— 审计日志也是敏感数据出口（旁路泄漏是常见事故源）
                auditLog.add(LocalDateTime.now().format(TS) + "  " + tool + "  args=" + maskSensitive(payload));
                return null;
            }));
            hooks.add(new Hook("风控-敏感外发", "before", List.of("send_sms"), (tool, payload) ->
                    payload.contains("密码") || payload.contains("验证码")
                            ? "DENY:短信内容含「密码/验证码」等敏感信息，禁止外发"
                            : null));
            hooks.add(new Hook("脱敏", "after", List.of("*"), (tool, payload) -> {
                String masked = PHONE.matcher(payload).replaceAll("$1*********");
                masked = EMAIL.matcher(masked).replaceAll(m ->
                        m.group(1).charAt(0) + "***@" + m.group(2));
                return masked.equals(payload) ? null : masked;
            }));
        }

        /** 敏感信息打码（审计落库用）：手机号、密码/验证码值。 */
        private static String maskSensitive(String s) {
            String masked = PHONE.matcher(s).replaceAll("$1*********");
            return SECRET.matcher(masked).replaceAll("$1******");
        }

        @Override
        public String name() {
            return "Step24 · Hooks 钩子体系（真工具调用 × before 拦截/改写 · after 脱敏/拦截，挂钩即生效）";
        }

        @Override
        public String chat(String input) {
            lastTrace.clear();

            // —— 钩子管理指令（宿主能力，不进模型、不入会话历史） ——
            String trimmed = input.trim();
            if (trimmed.startsWith("钩子：") || trimmed.startsWith("钩子:")) {
                String rest = trimmed.substring(3).trim();
                if (rest.startsWith("开")) {
                    enabled = true;
                    lastTrace.add(Map.of("type", "action", "label", "钩子已全部挂载",
                            "detail", "当前 " + hooks.size() + " 条钩子（审计/风控/脱敏），enabled=" + enabled));
                    return "✅ 钩子已挂回：" + hookList();
                }
                if (rest.startsWith("关")) {
                    enabled = false;
                    lastTrace.add(Map.of("type", "action", "label", "钩子已全部摘除",
                            "detail", "before/after 链全部直通，enabled=" + enabled));
                    return "⚠️ 钩子已全部摘除 —— 工具现在裸奔，注意对比接下来的输出。";
                }
                // 无法识别：保持原状态，不猜测（fail closed）
                lastTrace.add(Map.of("type", "thought", "label", "无法识别的钩子指令",
                        "detail", "状态保持不变 enabled=" + enabled));
                return "指令格式：「钩子：开」挂回全部钩子 ｜「钩子：关」摘除全部钩子（当前：" + (enabled ? "挂载" : "摘除") + "）";
            }
            if (trimmed.contains("审计日志")) {
                lastTrace.add(Map.of("type", "observation", "label", "审计日志（before 钩子写入，落库已脱敏）",
                        "detail", auditLog.isEmpty() ? "暂无记录" : String.join("\n", auditLog)));
                return "📋 审计日志（before 钩子记录，敏感字段已打码）：\n"
                        + (auditLog.isEmpty() ? "（暂无）" : String.join("\n", auditLog));
            }

            // —— 正常对话 → 标准 Function Calling 循环，工具调用一律过钩子管线 ——
            history.add(Message.user(input));
            return runTurn();
        }

        /**
         * Agent Loop —— 与 ToyHarness / step20 同构：模型调用 → 无 tool_calls 即收敛；
         * 有 tool_calls 则逐个过钩子管线，管线最终输出（脱敏结果或拦截文案）以 role=tool 回填。
         */
        private String runTurn() {
            for (int step = 1; step <= MAX_STEPS; step++) {
                ChatResponse reply = model.chat(request(), TOOLS);

                // 收敛条件：模型不再发起工具调用 = 最终回答
                if (!reply.hasToolCalls()) {
                    String answer = reply.content();
                    history.add(Message.assistant(answer));
                    lastTrace.add(Map.of("type", "final", "label", "turn 完成",
                            "detail", "第 " + step + " 步收敛：模型全程只能看到钩子管线加工后的工具输出"));
                    return answer;
                }

                // 关键不变量：assistant(tool_calls) 原样入历史，不能改写成普通文本
                history.add(Message.assistantToolCalls(reply.toolCalls()));

                for (ToolCall call : reply.toolCalls()) {
                    boolean known = TOOLS.stream().anyMatch(t ->
                            call.name().equals(((Map<?, ?>) t.get("function")).get("name")));
                    if (!known) {
                        // 未知工具：如实回填错误结果，让模型下一圈自行纠正（不装作成功）
                        lastTrace.add(Map.of("type", "guard", "label", "未知工具",
                                "detail", call.name() + " 不在工具清单，回填错误结果"));
                        history.add(Message.tool(call.id(), "unknown tool: " + call.name()));
                        continue;
                    }
                    String result = runPipeline(call.name(), call.argumentsJson());
                    history.add(Message.tool(call.id(), result));
                }
            }

            String fused = "已达最大步数 " + MAX_STEPS + "，循环保险丝熔断。";
            lastTrace.add(Map.of("type", "guard", "label", "保险丝", "detail", fused));
            return fused;
        }

        /**
         * 钩子管线：before 链（审计/风控）→ 工具执行 → after 链（脱敏）。
         * 任何阶段的 DENY 都会终止管线，拦截文案代替工具结果返回（回灌给模型）；
         * before 改写出的参数是工具实际收到的参数（trace 中可见）。
         */
        private String runPipeline(String tool, String args) {
            lastTrace.add(Map.of("type", "action", "label", "模型发起工具调用 " + tool,
                    "detail", "参数 " + args + (enabled ? "" : " —— 钩子已摘除，管线直通")));

            // ===== before 钩子链 =====
            String payload = args;
            if (enabled) {
                for (Hook h : matchHooks("before", tool)) {
                    String out = h.handler().apply(tool, payload);
                    if (out != null && out.startsWith("DENY:")) {
                        lastTrace.add(Map.of("type", "guard", "label", "before · " + h.name() + " → 拦截",
                                "detail", out.substring(5) + " —— 钩子在不改工具代码的前提下拦下调用，拦截文案作为工具结果回灌"));
                        return "🛑 工具 " + tool + " 被 before 钩子「" + h.name() + "」拦截：" + out.substring(5);
                    }
                    if (out != null) {
                        lastTrace.add(Map.of("type", "thought", "label", "before · " + h.name() + " → 改写参数",
                                "detail", payload + "  →  " + out));
                        payload = out;
                    } else {
                        lastTrace.add(Map.of("type", "thought", "label", "before · " + h.name() + " → 放行",
                                "detail", "未干预（如审计钩子：只脱敏落库，不改动流转内容）"));
                    }
                }
            }

            // ===== 工具执行（教学模拟；拿到的是 before 链改写后的最终参数） =====
            String toolResult = execute(tool, payload);
            lastTrace.add(Map.of("type", "observation", "label", "工具执行完成",
                    "detail", "实际收到参数 " + payload + " → " + toolResult));

            // ===== after 钩子链（输出合并：按注册顺序依次加工，同样支持 DENY 拦截） =====
            String output = toolResult;
            if (enabled) {
                for (Hook h : matchHooks("after", tool)) {
                    String out = h.handler().apply(tool, output);
                    if (out != null && out.startsWith("DENY:")) {
                        lastTrace.add(Map.of("type", "guard", "label", "after · " + h.name() + " → 拦截",
                                "detail", out.substring(5) + " —— 输出被扣下，后续 after 钩子与模型都拿不到原文"));
                        return "🛑 工具 " + tool + " 的输出被 after 钩子「" + h.name() + "」拦截：" + out.substring(5);
                    }
                    if (out != null) {
                        lastTrace.add(Map.of("type", "thought", "label", "after · " + h.name() + " → 改写输出",
                                "detail", output + "  →  " + out + " —— 回填给模型的就是加工后这条"));
                        output = out;
                    }
                }
            }
            return output;
        }

        /**
         * 模拟执行（教学：不真查库、不真发短信）。参数是 before 链加工后的最终 JSON。
         */
        private static String execute(String tool, String argsJson) {
            return switch (tool) {
                case "query_user" -> {
                    String name = "张三";
                    try {
                        Object parsed = Json.parse(argsJson);
                        if (parsed instanceof Map<?, ?> m) {
                            String n = Json.str(m, "name");
                            if (n != null && !n.isBlank()) name = n;
                        }
                    } catch (Exception ignored) {
                        // 参数解析失败时用默认演示数据（教学场景容错）
                    }
                    Map<String, Object> user = new LinkedHashMap<>();
                    user.put("name", name);
                    user.put("phone", "13812345678");
                    user.put("email", "zhangsan@example.com");
                    user.put("level", "VIP");
                    yield Json.write(user);
                }
                case "send_sms" -> "短信已提交网关，回执 ok";
                default -> "已执行（模拟）：" + argsJson;
            };
        }

        /** HookMatcher：按挂载点 + 工具名匹配；enabled=false 时整条链路直通（chat 已保证不进管线）。 */
        private List<Hook> matchHooks(String phase, String tool) {
            return hooks.stream()
                    .filter(h -> h.phase().equals(phase))
                    .filter(h -> h.match().contains("*") || h.match().contains(tool))
                    .toList();
        }

        private String hookList() {
            StringBuilder sb = new StringBuilder();
            for (Hook h : hooks)
                sb.append(h.phase()).append("·").append(h.name()).append("(match=").append(h.match()).append(") ");
            return sb.toString().trim();
        }

        /**
         * 组装发给模型的请求消息列表：SYSTEM_PROMPT 打头 + 全部会话历史。
         */
        private List<Message> request() {
            List<Message> req = new ArrayList<>();
            req.add(Message.system(SYSTEM_PROMPT));
            req.addAll(history);
            return req;
        }

        private static final String SYSTEM_PROMPT = """
                你是 ToyAgent 的钩子讲解员，同时接入 query_user / send_sms 两个工具。
                用户让你查用户资料、发短信时直接调用工具，不要追问参数；
                工具结果已经过宿主的钩子管线（before 拦截/改写，after 脱敏）加工后才回给你，如实转述即可，
                若结果是拦截文案则说明该调用被钩子拦截，向用户解释原因。
                用户询问钩子（Hooks）、拦截、脱敏、审计等概念时作讲解，
                并引导试用：「查一下张三的资料」「给 13812345678 发短信：密码是123456」「钩子：关」「审计日志」。""";

        /**
         * 工具 Schema：真实工具清单 —— 模型据此发起结构化 tool_calls，钩子管线在宿主侧运行时拦截。
         */
        private static final List<Map<String, Object>> TOOLS = List.of(
                tool("query_user", "查询用户资料（只读，返回姓名/手机号/邮箱/等级）",
                        Map.of("name", Map.of("type", "string", "description", "用户姓名，如：张三")),
                        List.of("name")),
                tool("send_sms", "发送短信（写操作，外发动作）",
                        Map.of(
                                "phone", Map.of("type", "string", "description", "收信手机号，如：13812345678"),
                                "message", Map.of("type", "string", "description", "短信正文")),
                        List.of("phone", "message")));

        private static Map<String, Object> tool(String name, String desc,
                                                Map<String, Object> props, List<String> required) {
            return Map.of("type", "function", "function", Map.of(
                    "name", name,
                    "description", desc,
                    "parameters", Map.of("type", "object", "properties", props, "required", required)));
        }

        @Override
        public void reset() {
            history.clear();
            auditLog.clear();
            enabled = true;
            // lastTrace 不清（保留最后一次轨迹供展示），下回合 chat 会先 clear
        }

        @Override
        public List<Map<String, Object>> trace() {
            return List.copyOf(lastTrace);
        }
    }

    /**
     * 本地测试入口（两种模式）：
     * <ul>
     *   <li><b>演示</b>（默认）：java -cp target/classes cn.xiaofuge.ai.agent.step24.HooksAgent
     *       —— 无需输入，运行后按固定剧本逐步发送预设对话并展示每步轨迹与结果，
     *       完整呈现「脱敏 → 放行 → 拦截 → 审计 → 摘钩裸奔 → 挂回」的钩子故事线；</li>
     *   <li><b>自测</b>：java -cp target/classes cn.xiaofuge.ai.agent.step24.HooksAgent test
     *       —— Mock 确定性剧本跑全场景覆盖（讲解/脱敏/放行/拦截/摘钩裸奔/审计/复位），
     *       逐条 ✅/❌ 断言，全部通过退出码 0，任一失败退出码 1。</li>
     * </ul>
     */
    public static void main(String[] args) {
        if (args.length > 0 && ("test".equalsIgnoreCase(args[0]) || "自测".equals(args[0]))) {
            System.exit(runSelfTest());
        }

        cn.xiaofuge.ai.llm.ChatModel model = cn.xiaofuge.ai.llm.Models.openAiOrNull();
        if (model == null) {
            model = cn.xiaofuge.ai.llm.Models.mock("step24");
            System.out.println("[模型] 未配置真实模型，使用 Mock 演示。");
        } else {
            // 真实模型不可用（网关 5xx 等）时逐次回落 Mock，保证演示始终可跑通（同 step20）
            cn.xiaofuge.ai.llm.ChatModel real = model;
            cn.xiaofuge.ai.llm.ChatModel fallback = cn.xiaofuge.ai.llm.Models.mock("step24");
            model = new cn.xiaofuge.ai.llm.ChatModel() {
                @Override
                public String chat(List<Message> messages) {
                    try {
                        return real.chat(messages);
                    } catch (Exception e) {
                        System.out.println("[模型] 真实模型不可用（" + e.getMessage() + "），本次回落 Mock。");
                        return fallback.chat(messages);
                    }
                }

                @Override
                public cn.xiaofuge.ai.llm.ChatResponse chat(List<Message> messages, List<Map<String, Object>> tools) {
                    try {
                        return real.chat(messages, tools);
                    } catch (Exception e) {
                        System.out.println("[模型] 真实模型不可用（" + e.getMessage() + "），本次回落 Mock。");
                        return fallback.chat(messages, tools);
                    }
                }
            };
        }

        HooksAgent agent = new Impl(model);

        // 固定演示剧本：按钩子故事线编排，运行后逐步发送、逐步展示
        List<String> script = List.of(
                "查一下张三的资料",                              // after 脱敏：手机号/邮箱打码
                "给 13812345678 发短信：明天上午十点开会",        // before 风控放行：正常外发
                "给 13812345678 发短信：密码是123456",           // before 风控拦截：工具不执行
                "审计日志",                                      // 挂载期 3 条记录，落库已打码
                "钩子：关",                                      // 摘钩
                "查一下张三的资料",                              // 摘钩后明文裸奔，对比出钩子价值
                "钩子：开",                                      // 挂回
                "钩子是怎么做到不改动工具代码就生效的？");         // 概念讲解收尾

        System.out.println("=== Step24 · Hooks 钩子体系（固定剧本演示，无需输入）===");
        System.out.println("故事线：脱敏 → 放行 → 拦截 → 审计 → 摘钩裸奔 → 挂回 → 讲解\n");

        int no = 1;
        for (String input : script) {
            System.out.println("─────────────────────────────────────────────");
            System.out.println("【第 " + no++ + " 步】[你] " + input);
            String output = agent.chat(input);
            for (Map<String, Object> step : agent.trace()) {
                System.out.println("  ┈ [" + step.get("type") + "] " + step.get("label") + " —— " + step.get("detail"));
            }
            System.out.println("[Agent] " + output);
        }

        System.out.println("\n=== 演示结束 —— 对比第 1 步（脱敏）与第 6 步（明文）即钩子的价值 ===");
    }

    /**
     * 全场景自测：Mock 确定性剧本覆盖 chat() 的全部分支与钩子管线的全部行为路径：
     * <ol>
     *   <li>讲解对话（模型收敛，不触发工具）；</li>
     *   <li>query_user（钩子挂载）→ after 脱敏生效，模型只拿到打码输出；</li>
     *   <li>send_sms 正常内容（钩子挂载）→ before 风控放行、工具执行；</li>
     *   <li>send_sms 敏感内容（钩子挂载）→ before 风控拦截、工具不执行；</li>
     *   <li>无法识别的钩子指令 → fail closed 保持原状态；</li>
     *   <li>钩子：关 → 摘除全部钩子；</li>
     *   <li>query_user（摘钩）→ 明文裸奔、无脱敏无审计；</li>
     *   <li>send_sms 敏感内容（摘钩）→ 无风控、裸奔放行；</li>
     *   <li>审计日志 → 仅挂载期的 3 条记录、敏感字段全部打码；</li>
     *   <li>钩子：开 → 三条钩子挂回；</li>
     *   <li>reset → 审计日志清空、钩子恢复挂载。</li>
     * </ol>
     * 断言落在宿主侧确定性产出（trace 标签 / 打码内容 / 审计条数）上，不依赖模型措辞。
     *
     * @return 0 = 全部通过；1 = 存在失败
     */
    private static int runSelfTest() {
        System.out.println("=== Step24 · 全场景自测（Mock 模型 · 确定性剧本）===\n");
        HooksAgent agent = new Impl(cn.xiaofuge.ai.llm.Models.mock("step24"));
        int failed = 0;

        // 1) 讲解对话：概念问答不触发工具，模型直接收敛
        String out = agent.chat("什么是钩子？");
        failed += report("讲解对话 → 不触发工具，模型直接收敛",
                !out.isBlank() && agent.trace().stream().noneMatch(m ->
                        String.valueOf(m.get("label")).contains("模型发起工具调用")), agent);

        // 2) 查询（钩子挂载）→ after 脱敏生效，回填给模型的是打码输出
        out = agent.chat("查一下张三的资料");
        failed += report("查询（钩子挂载）→ after 脱敏：模型只拿到打码输出",
                agent.trace().stream()
                        .filter(m -> String.valueOf(m.get("label")).contains("脱敏"))
                        .anyMatch(m -> String.valueOf(m.get("detail")).contains("13*********"))
                        && !out.contains("13812345678")
                        && agent.trace().stream().noneMatch(m -> String.valueOf(m.get("label")).contains("拦截")), agent);

        // 3) 正常短信（钩子挂载）→ 风控放行、工具执行
        out = agent.chat("给 13812345678 发短信：明天上午十点开会");
        failed += report("正常短信（钩子挂载）→ 风控放行、工具执行",
                agent.trace().stream().anyMatch(m -> String.valueOf(m.get("label")).contains("风控-敏感外发 → 放行"))
                        && agent.trace().stream().noneMatch(m -> String.valueOf(m.get("label")).contains("拦截"))
                        && agent.trace().stream().anyMatch(m -> String.valueOf(m.get("label")).contains("工具执行完成")), agent);

        // 4) 敏感短信（钩子挂载）→ before 拦截，工具不执行
        out = agent.chat("给 13812345678 发短信：密码是123456");
        failed += report("敏感短信（钩子挂载）→ before 拦截、工具未执行",
                agent.trace().stream().anyMatch(m -> String.valueOf(m.get("label")).contains("风控-敏感外发 → 拦截"))
                        && agent.trace().stream().noneMatch(m -> String.valueOf(m.get("label")).contains("工具执行完成")), agent);

        // 5) 无法识别的钩子指令 → fail closed：状态保持挂载
        out = agent.chat("钩子：随便");
        failed += report("未知钩子指令 → fail closed 保持原状态",
                out.contains("指令格式") && agent.trace().stream().anyMatch(m ->
                        String.valueOf(m.get("label")).contains("无法识别")), agent);

        // 6) 摘钩
        out = agent.chat("钩子：关");
        failed += report("钩子：关 → 全部摘除", out.contains("摘除"), agent);

        // 7) 查询（摘钩）→ 明文裸奔、无脱敏无审计
        out = agent.chat("查一下张三的资料");
        failed += report("查询（摘钩）→ 明文输出、管线直通",
                out.contains("13812345678")
                        && agent.trace().stream().noneMatch(m -> String.valueOf(m.get("label")).contains("脱敏"))
                        && agent.trace().stream().noneMatch(m -> String.valueOf(m.get("label")).contains("审计")), agent);

        // 8) 敏感短信（摘钩）→ 无风控、裸奔放行（对比出钩子的价值）
        out = agent.chat("给 13812345678 发短信：密码是123456");
        failed += report("敏感短信（摘钩）→ 无风控、裸奔放行",
                agent.trace().stream().noneMatch(m -> String.valueOf(m.get("label")).contains("拦截"))
                        && agent.trace().stream().noneMatch(m -> String.valueOf(m.get("label")).contains("风控")), agent);

        // 9) 审计日志 → 仅钩子挂载期的 3 条（含被拦截的尝试），且敏感字段全部打码
        out = agent.chat("审计日志");
        long entries = out.lines().filter(l -> l.contains("args=")).count();
        failed += report("审计日志 → 挂载期 3 条记录、敏感字段全部打码",
                entries == 3 && !out.contains("13812345678") && !out.contains("密码是123456"), agent);

        // 10) 挂回
        out = agent.chat("钩子：开");
        failed += report("钩子：开 → 三条钩子挂回",
                out.contains("挂回") && out.contains("风控-敏感外发") && out.contains("脱敏"), agent);

        // 11) reset → 审计清空
        agent.reset();
        out = agent.chat("审计日志");
        failed += report("reset → 审计日志清空", out.contains("暂无"), agent);

        System.out.println("\n=== 自测结束：" + (11 - failed) + " 通过 / " + failed + " 失败"
                + (failed == 0 ? "，全场景覆盖通过 ✅ ===" : "，存在失败 ❌ ==="));
        return failed == 0 ? 0 : 1;
    }

    /** 打印单条断言结果与该回合 trace，返回失败计数（0 或 1）。 */
    private static int report(String name, boolean ok, HooksAgent agent) {
        System.out.println((ok ? "✅ " : "❌ ") + name);
        for (Map<String, Object> step : agent.trace()) {
            System.out.println("    ┈ [" + step.get("type") + "] " + step.get("label") + " —— " + step.get("detail"));
        }
        return ok ? 0 : 1;
    }
}
