package cn.xiaofuge.ai.llm;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import java.util.ArrayList;

/**
 * 教学演示用 Mock 模型：不联网、不花钱，让 12 个场景开箱即跑。
 * <p>
 * 它并非"真智能"，而是按场景预设了符合协议的返回（例如工具调用时
 * 返回 JSON 决策、ReAct 时返回 Thought/Action），让学习者可以完整
 * 观察智能体的「骨架」如何运转。配置真实 API Key 后骨架不变，
 * 换上真大脑即可。
 */
public final class MockChatModel implements ChatModel {

    private final String scenario;

    public MockChatModel(String scenario) {
        this.scenario = scenario;
    }

    @Override
    public String chat(List<Message> messages) {
        String system = messages.get(0).content();
        String last = lastUserText(messages);
        String all = messages.stream().map(Message::content).reduce("", (a, b) -> a + "\n" + b);

        return switch (scenario) {
            case "step01" -> mockChat(last);
            case "step02" -> mockPrompt(last, system);
            case "step03" -> mockReAct(all, last);
            case "step05" -> mockMemory(all, last);
            case "step06" -> mockRouter(last);
            case "step09" -> mockMcp(last);
            case "step09-real" -> mockMcpReal(last);
            case "step10" -> mockSkill(all, last);
            case "step07" -> mockRag(all, last);
            case "step12" -> mockMulti(all, system);
            case "step16" -> mockWorkflow(all, last);
            case "step19" -> mockAsk(all, last);
            case "step20" -> mockApproval(last);
            case "step21" -> mockSandbox(last);
            case "step22" -> mockEvent(all, last);
            case "step23" -> mockPlugin(all, last);
            case "step13" -> mockSubagent(all, last, system);
            case "step24" -> mockHooks(all, last, system);
            case "step14" -> mockA2a(all, last, system);
            default -> "（Mock 模型）收到：" + last;
        };
    }

    /**
     * 带 tools 的标准 Function Calling（Mock 侧同协议应答）：
     * 最后一轮消息是 role=tool 时给出最终回答，否则按语义发起结构化 tool_calls。
     * step04（手写清单）、step11（注册表生成清单）、step15（运行时外壳）、
     * step16（工作流工具节点）与 step17（ReAct 运行时）共用同一协议链路。
     */
    @Override
    public ChatResponse chat(List<Message> messages, List<Map<String, Object>> tools) {
        boolean registryScenario = "step11".equals(scenario);
        // 工作流路由（step16）：choose_route 结构化选择分支，与 step10 的 choose_skill 同构
        if (toolListHas(tools, "choose_route")) {
            String lastUser = lastUserText(messages);
            boolean needsTool = lastUser.contains("天气") || lastUser.contains("weather")
                    || lastUser.matches(".*\\d+\\s*[+\\-*/]\\s*\\d+.*");
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "choose_route",
                    Json.write(Map.of("next", needsTool ? "tool" : "faq", "reason", "依据输入语义选择分支")))));
        }
        if ("step13".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockSubagentToolCall(messages);
        }
        if ("step14".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockA2aToolCall(messages);
        }
        // step19：模型自主调用 ask_user_question 工具，人工答复以 role=tool 结果回填后续跑
        if ("step19".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockAskToolCall(messages);
        }
        // step20：高危动作是普通工具，宿主门禁拦截审批；批准/拒绝以 role=tool 结果回填后续跑
        if ("step20".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockApprovalToolCall(messages);
        }
        // step24：查人/发短信由模型发起结构化 tool_calls，宿主钩子管线加工后的输出以 role=tool 回填
        if ("step24".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockHooksToolCall(messages);
        }
        // step21：模型发起 shell_execute，宿主四层沙箱校验，verdict（放行/拦截）以 role=tool 回填
        if ("step21".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockSandboxToolCall(messages);
        }
        // step25：CLI 智能体以标准 Function Calling 发起 run_command，命令输出以 role=tool 回填后收尾
        if ("step25".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockCliToolCall(messages);
        }
        // step26：定时工具以标准 Function Calling 发起 schedule_task 等，宿主执行结果以 role=tool 回填
        if ("step26".equals(scenario) && tools != null && !tools.isEmpty()) {
            return mockScheduleToolCall(messages);
        }
        if (("step04".equals(scenario) || "step15".equals(scenario) || "step16".equals(scenario)
                || "step17".equals(scenario) || "step18".equals(scenario) || registryScenario)
                && tools != null && !tools.isEmpty()) {
            Message last = messages.get(messages.size() - 1);
            // step17 死循环剧本优先：echo 的结果喂回后模型"仍不满足"，继续发起 echo —— 直到保险丝起跳
            if ("step17".equals(scenario) && "tool".equals(last.role())
                    && last.content().startsWith("echo:")) {
                return new ChatResponse("", List.of(new ToolCall("mock-call-" + last.toolCallId(), "echo",
                        Json.write(Map.of("text", "tick")))));
            }
            if ("step18".equals(scenario) && "tool".equals(last.role())) {
                String observations = recentToolObservations(messages);
                String answer = "已完成工具调用：" + clip(observations);
                if (observations.contains("名字=") && observations.contains("喜好=")) {
                    answer = "你的名字和喜好都从 memory 工具读取到了。";
                } else if (observations.contains("已保存 名字") && observations.contains("已保存 喜好")) {
                    answer = "名字和喜好都已写入 memory。";
                } else if (last.content().matches("\\d+(?:\\.\\d+)?")) {
                    answer = "计算结果是 " + last.content() + "。";
                } else if (last.content().startsWith("已保存")) {
                    answer = last.content() + "之后随时可以读取。";
                }
                return new ChatResponse(answer + " 结合工具结果和记忆，本轮链路已闭环。", List.of());
            }
            if ("tool".equals(last.role())) {
                String tail = switch (scenario) {
                    case "step11" -> " —— 执行器全程只查注册表，不认识任何具体工具。";
                    case "step15" -> " —— 守卫放行、协议闭环、保险丝未触发，运行时全程护航。";
                    case "step17" -> " —— 观察结果按 tool_call_id 回填后，turn 内继续续步直到模型给出最终答案。";
                    default -> " —— 工具调用链闭环完成。";
                };
                return new ChatResponse(
                        "根据工具返回的结果：" + clip(last.content()) + "，这就是你要的答案" + tail, List.of());
            }
            // step17 专属剧本：「死循环测试」发起 echo（Mock 模拟失控场景）
            String lastUser = lastUserText(messages);
            if ("step17".equals(scenario) && (lastUser.contains("死循环") || lastUser.contains("循环测试"))) {
                return new ChatResponse("", List.of(new ToolCall("mock-call-1", "echo",
                        Json.write(Map.of("text", "tick")))));
            }
            if (!"step18".equals(scenario) && (lastUser.contains("天气") || lastUser.contains("weather"))) {
                return new ChatResponse("", List.of(new ToolCall("mock-call-1", "get_weather",
                        Json.write(Map.of("city", findCity(lastUser))))));
            }
            Matcher m = Pattern.compile("(\\d+\\s*[+\\-*/]\\s*\\d+)").matcher(lastUser);
            if (!"step18".equals(scenario) && m.find()) {
                return new ChatResponse("", List.of(new ToolCall("mock-call-1", "calculator",
                        Json.write(Map.of("expression", m.group(1))))));
            }
            if (registryScenario && (lastUser.contains("几点") || lastUser.contains("时间"))) {
                return new ChatResponse("", List.of(new ToolCall("mock-call-1", "get_time",
                        Json.write(Map.of()))));
            }
            String direct = "这个问题不需要调用工具，我直接回答：「" + clip(lastUser) + "」—— 工具调用的关键在于：模型自己判断「要不要用工具、用哪个、参数是什么」。";
            if ("step18".equals(scenario)) {
                if (lastUser.contains("我叫什么") || lastUser.contains("我喜欢什么") || lastUser.contains("我是谁")) {
                    List<ToolCall> reads = new ArrayList<>();
                    if (lastUser.contains("我叫什么") || lastUser.contains("我是谁")) {
                        reads.add(new ToolCall("mock-memory-read-name", "memory",
                                Json.write(Map.of("command", "read", "key", "名字"))));
                    }
                    if (lastUser.contains("我喜欢什么")) {
                        reads.add(new ToolCall("mock-memory-read-like", "memory",
                                Json.write(Map.of("command", "read", "key", "喜好"))));
                    }
                    return new ChatResponse("", reads);
                }
                if (lastUser.contains("我叫") || lastUser.contains("我的名字") || lastUser.contains("记住我叫")) {
                    String name = findName(lastUser);
                    List<ToolCall> writes = new ArrayList<>();
                    writes.add(new ToolCall("mock-memory-write-name", "memory",
                            Json.write(Map.of("command", "write", "key", "名字", "value", name))));
                    if (lastUser.contains("喜欢")) {
                        writes.add(new ToolCall("mock-memory-write-like", "memory",
                                Json.write(Map.of("command", "write", "key", "喜好", "value", findPreference(lastUser)))));
                    }
                    return new ChatResponse("", writes);
                }
                List<ToolCall> calls = new ArrayList<>();
                if (lastUser.contains("天气") || lastUser.contains("weather")) {
                    calls.add(new ToolCall("mock-weather-1", "get_weather",
                            Json.write(Map.of("city", findCity(lastUser)))));
                }
                Matcher matcher = Pattern.compile("(\\d+\\s*[+\\-*/]\\s*\\d+)").matcher(lastUser);
                if (matcher.find()) {
                    calls.add(new ToolCall("mock-calc-1", "calculator",
                            Json.write(Map.of("expression", matcher.group(1)))));
                }
                if (lastUser.contains("几点") || lastUser.contains("时间")) {
                    calls.add(new ToolCall("mock-time-1", "get_time", Json.write(Map.of())));
                }
                if (!calls.isEmpty()) {
                    return new ChatResponse("", calls);
                }
                direct = "结合当前上下文直接回答：「" + clip(lastUser) + "」。标准工具协议下，只有需要外部状态时才发起 tool_calls。";
            }
            if ("step17".equals(scenario)) {
                long turns = messages.stream().filter(msg -> "user".equals(msg.role())).count();
                direct = "（Mock 模型）本轮带着 " + (messages.size() - 1)
                        + " 条已按预算裁剪的会话历史调用模型，无需工具直接作答。多聊几轮，可在轨迹里看到「上下文裁剪」事件"
                        + (turns > 1 ? "（这是本会话第 " + turns + " 个 turn）。" : "。");
            }
            return new ChatResponse(direct, List.of());
        }
        return new ChatResponse(chat(messages), List.of());
    }

    private String lastUserText(List<Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).role().equals("user")) return messages.get(i).content();
        }
        return "";
    }

    /** 判断 tools 清单里是否声明了某个工具名（按 OpenAI tools 协议的 function.name）。 */
    private static boolean toolListHas(List<Map<String, Object>> tools, String name) {
        if (tools == null) return false;
        for (Map<String, Object> t : tools) {
            if (t.get("function") instanceof Map<?, ?> fn && name.equals(fn.get("name"))) return true;
        }
        return false;
    }

    // ------------------------------------------------------------- step01 对话

    private String mockChat(String input) {
        if (input.contains("你好") || input.contains("hi") || input.contains("hello")) {
            return "你好！我是 ToyAgent 里的最小智能体。我的全部实现只有一个方法：chat(input)。输入进来，模型处理，回答出去 —— 这就是智能体的最小 MVP。";
        }
        return "（Mock 模型）已收到你的消息：「" + clip(input) + "」。\n"
                + "Step01 的实现没有策略、没有工具、没有记忆 —— 每次对话都是一次独立的「输入 → 模型 → 输出」。\n"
                + "配置真实 API Key 后，这句回复将由真实大模型生成。继续试试右边的示例问题吧。";
    }

    // ------------------------------------------------------------- step02 提示词

    private String mockPrompt(String input, String system) {
        boolean oneLine = input.contains("一句话");
        if (oneLine) {
            return "好的，遵守「一句话」约束：智能体就是一个用大模型做决策、用工具做执行的程序。";
        }
        return "好的，我是你的技术助理（角色由系统提示词设定）。「" + clip(input) + "」可以这样理解：\n\n"
                + "1. 定义 —— 智能体 = 大模型(大脑) + 工具(手脚) + 循环(节拍)。\n"
                + "2. 原理 —— 模型根据系统提示词中的人设与约束来组织回答，本条回复就是模板化输出的效果。\n"
                + "3. 建议 —— 好提示词 = 明确角色 + 交代背景 + 给出任务与约束，这正是 Step02 代码里 systemPrompt 的三层结构。\n\n"
                + "（Mock 模型按系统提示词的格式约定作答；真实模型会表现出同样的角色倾向。）";
    }

    // ------------------------------------------------------------- step03 ReAct

    private String mockReAct(String all, String last) {
        if (all.contains("Observation:")) {
            String obs = extractAfter(all, "Observation:");
            return Json.write(Map.of(
                    "thought", "已拿到工具观察结果，可以回答用户了",
                    "final", "根据工具查询结果：" + clip(obs) + " —— 这就是 ReAct：先想（Thought）、再做（Action）、看结果（Observation），直到能给出最终答案（Final Answer）。"));
        }
        if (last.matches(".*\\d+\\s*[+\\-*/]\\s*\\d+.*")) {
            Matcher m = Pattern.compile("(\\d+\\s*[+\\-*/]\\s*\\d+)").matcher(last);
            String expr = m.find() ? m.group(1) : "1+1";
            return Json.write(Map.of(
                    "thought", "这是一个算式，我不能心算，应该调用计算器工具保证准确",
                    "action", "calculator",
                    "action_input", expr));
        }
        String city = findCity(last);
        return Json.write(Map.of(
                "thought", "用户询问了天气相关的问题，我需要先调用天气工具获取实时数据",
                "action", "get_weather",
                "action_input", city));
    }

    // ------------------------------------------------------------- step05 记忆

    private String mockMemory(String all, String last) {
        // 从完整对话历史里找"我叫X"，真实体现"记忆 = 把历史放进上下文"
        Matcher m = Pattern.compile("我叫([\\u4e00-\\u9fa5A-Za-z0-9]{1,10})").matcher(all);
        String remembered = null;
        while (m.find()) remembered = m.group(1);

        if (last.contains("我叫")) {
            return "你好，" + remembered + "！我已把你的名字放进对话历史（注意看右侧的「记忆窗口」计数）。";
        }
        if (last.contains("叫什么") || last.contains("记得") || last.contains("谁")) {
            return remembered != null
                    ? "当然记得，你叫「" + remembered + "」。我没有数据库 —— 是因为之前那轮对话还在上下文窗口里，这就是短期记忆的全部秘密。"
                    : "目前的历史里还没有你的名字，先告诉我「我叫XX」吧。";
        }
        if (last.contains("压缩") || last.contains("总结")) {
            return "已对历史对话做了压缩摘要：保留关键事实（如你的名字、讨论主题），丢弃寒暄与重复内容 —— 滑窗 + 摘要，就是上下文工程最常用的两板斧。";
        }
        return "（Mock 模型）这一轮我带着 " + countHistory(all) + " 条历史消息在工作。多轮对话 = 每次都把「系统提示词 + 全部历史 + 新输入」发给模型。";
    }

    private long countHistory(String all) {
        return all.lines().filter(l -> !l.isBlank()).count();
    }

    // ------------------------------------------------------------- step06 路由

    private String mockRouter(String last) {
        String intent;
        if (last.contains("天气") || last.contains("weather")) intent = "weather";
        else if (last.matches(".*\\d+\\s*[+\\-*/]\\s*\\d+.*")) intent = "math";
        else intent = "chat";
        return Json.write(Map.of(
                "intent", intent,
                "reason", "根据用户输入关键词与语义判断下一步走向"));
    }

    // ------------------------------------------------------------- step09 MCP

    private String mockMcp(String last) {
        // 工具结果回填轮：不再发起调用
        if (last.contains("工具结果") || last.contains("Observation")) {
            String fact = extractAfter(last, "工具结果");
            return "基于 MCP Server 返回的事实：" + (fact.isBlank() ? clip(last) : clip(fact)) + " —— 标准协议下的调用链闭环完成。";
        }
        if (last.contains("天气") || last.contains("weather")) {
            return Json.write(Map.of(
                    "method", "tools/call",
                    "params", Map.of("name", "get_weather", "arguments", Map.of("city", findCity(last)))));
        }
        return "（Mock 模型）MCP 的核心是把「工具」标准化：统一注册、统一发现（tools/list）、统一调用（tools/call）。这个问题我直接回答即可，无需调用工具。";
    }

    /** step09-real：真实对接百度 AI 搜索 MCP Server。Mock 只负责"决策"，工具调用是真的走网络。 */
    private String mockMcpReal(String last) {
        // 工具结果回填轮：不再发起调用
        if (last.contains("工具结果")) {
            String fact = extractAfter(last, "工具结果");
            return "基于百度 AI 搜索 MCP Server 返回的事实：" + (fact.isBlank() ? clip(last) : clip(fact))
                    + " —— 真实协议链路（SSE 长连接 + JSON-RPC）闭环完成。";
        }
        return Json.write(Map.of(
                "method", "tools/call",
                "params", Map.of("name", "AIsearch", "arguments", Map.of("query", last))));
    }

    // ------------------------------------------------------------- step10 技能

    private String mockSkill(String all, String last) {
        // 技能执行轮：travel_plan 技能内的模型调用按角色作答
        if (all.contains("旅行顾问")) {
            return "杭州出行攻略：① 当前晴，27℃，适宜户外；② 建议上午游西湖，下午避晒逛馆；③ 早晚温差小，轻装出行即可。（由 L1 技能组合天气与时间工具产出）";
        }
        String skill;
        if (last.contains("旅行") || last.contains("攻略") || last.contains("旅游")) skill = "travel_plan";
        else if (last.contains("天气")) skill = "weather_report";
        else skill = "free_chat";
        return Json.write(Map.of(
                "skill", skill,
                "reason", "依据输入语义匹配已注册技能"));
    }

    // ------------------------------------------------------------- step07 RAG

    private String mockRag(String all, String last) {
        String ctx = extractAfter(all, "【参考资料】");
        if (!ctx.isBlank()) {
            String firstLine = ctx.lines().findFirst().orElse("相关资料");
            return "根据检索到的资料：「" + clip(firstLine) + "」……\n\n"
                    + "回答基于知识库片段 [1][2] 生成 —— 模型只负责「戴着资料说话」，事实由检索保证，这就是 RAG 解决模型幻觉与知识过期的思路。";
        }
        return "（Mock 模型）知识库中未命中相关片段时，我会如实回答不知道，而不是编造 —— 拒答也是 RAG 的重要能力。";
    }

    // ------------------------------------------------------------- step12 多智能体

    private String mockMulti(String all, String system) {
        if (system.contains("规划者")) {
            return Json.write(Map.of(
                    "plan", List.of(
                            Map.of("role", "研究员", "task", "围绕主题收集要点"),
                            Map.of("role", "写手", "task", "把要点组织成一篇短文"),
                            Map.of("role", "审查员", "task", "检查事实与结构，不通过则打回"))));
        }
        if (system.contains("研究员")) {
            return "研究笔记：① 智能体的本质是模型驱动的循环；② 工具扩展了模型的行动边界；③ 工程化决定上限。";
        }
        if (system.contains("审查员")) {
            return Json.write(Map.of("pass", true, "comment", "结构完整、表述准确，建议保留要点式风格"));
        }
        if (all.contains("研究笔记")) {
            return "短文：智能体并不神秘 —— 它是一个让大模型「边想边做」的循环程序：模型负责决策，工具负责执行，记忆负责延续，工程负责兜底。（由写手智能体基于研究笔记产出）";
        }
        return "（Mock 模型）已收到任务。";
    }

    // ------------------------------------------------------------- step16 工作流

    /** 工作流的纯生成节点（faq / polish）走无 tools 的普通对话，按节点身份作答。 */
    private String mockWorkflow(String all, String last) {
        if (all.contains("[节点:polish]")) {
            String base = extractAfter(all, "前序产出: ").lines().findFirst().orElse("");
            return base.isBlank() ? "润色完成：「" + clip(last) + "」。" : "润色完成：" + clip(base);
        }
        return "这是 FAQ 节点的直接回答。「" + clip(last) + "」属于常见问题，无需工具，命中预设答案后进入 polish 润色。";
    }

    // ------------------------------------------------------------- step19 人工介入

    /** 缺关键信息时发起 ask_user_question；「人工答复：」回填后带着完整信息完成任务。 */
    private String mockAsk(String all, String last) {
        if (all.contains("人工答复：")) {
            String ans = extractAfter(all, "人工答复：").lines().findFirst().orElse("上海");
            String from = ans.contains("上海") ? "上海" : ans.contains("杭州") ? "杭州" : ans.contains("广州") ? "广州" : clip(ans);
            return Json.write(Map.of(
                    "final", "已为你预订：" + from + " → 北京，明日 08:30 起飞，经济舱 ¥1,280（模拟出票）。"
                            + "刚才缺出发地时我没有瞎猜，而是问了人 —— 这就是 ask_user_question 的人机协同闭环。"));
        }
        if (last.contains("机票") || last.contains("订") || last.contains("出行")) {
            return Json.write(Map.of(
                    "ask", "预订机票需要确认出发地 —— 请问从哪个城市出发？（可选：北京 / 上海 / 杭州 / 广州）"));
        }
        return Json.write(Map.of(
                "final", "（Mock 模型）信息完整的问题我直接回答。想看人工介入：发「帮我订一张去北京的机票」，我会停下来向你确认出发地。"));
    }

    /**
     * tools 协议链路：模型自主发起 ask_user_question 的结构化 tool_calls；
     * 人工答复按 tool_call_id 以 role=tool 结果回填后，模型续跑完成任务。
     */
    private ChatResponse mockAskToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            // 人工答复回填：declined 记录拒绝，否则从工具结果里取出发地出票
            if (Pattern.compile("\"declined\"\\s*:\\s*true").matcher(last.content()).find()) {
                return new ChatResponse(
                        "好的 —— 你没有提供出发地，我就不瞎猜了：本次预订无法完成。"
                                + "随时补充出发城市，我会立刻继续。", List.of());
            }
            Matcher ans = Pattern.compile("\"answer\"\\s*:\\s*\"([^\"]*)\"").matcher(last.content());
            String from = "未知城市";
            if (ans.find()) {
                String a = ans.group(1);
                from = a.contains("上海") ? "上海" : a.contains("杭州") ? "杭州" : a.contains("广州") ? "广州" : clip(a);
            }
            return new ChatResponse(
                    "已为你预订：" + from + " → 北京，明日 08:30 起飞，经济舱 ¥1,280（模拟出票）。"
                            + "刚才缺出发地时我没有瞎猜，而是调用 ask_user_question 问了人 —— 人机协同闭环。", List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("机票") || lastUser.contains("订") || lastUser.contains("出行")) {
            return new ChatResponse("", List.of(new ToolCall("mock-ask-1", "ask_user_question",
                    Json.write(Map.of("questions", List.of(Map.of(
                            "question", "预订机票需要确认出发地 —— 请问从哪个城市出发？",
                            "options", List.of("北京", "上海", "杭州", "广州"))))))));
        }
        return new ChatResponse(
                "（Mock 模型）信息完整的问题我直接回答。想看人工介入：发「帮我订一张去北京的机票」，"
                        + "我会调用 ask_user_question 向你确认出发地。", List.of());
    }

    // ------------------------------------------------------------- step20 审批门禁

    /**
     * tools 协议链路：高危动作（send_email / delete_file / shell_execute）是普通工具，
     * 模型正常发起结构化 tool_calls；宿主门禁拦截审批后，
     * 人的决策（批准 / 拒绝）以 role=tool 结果回填，模型续跑完成任务。
     */
    private ChatResponse mockApprovalToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            // 审批决策回填：denied 记录拒绝（模型自行收场），否则基于执行结果收尾
            if (Pattern.compile("\"denied\"\\s*:\\s*true").matcher(last.content()).find()) {
                return new ChatResponse(
                        "好的 —— 你拒绝了这次高危操作，我不会尝试绕过审批：邮件未发送。"
                                + "如果你愿意，我可以先起草邮件内容给你过目，确认后再走审批发送。",
                        List.of());
            }
            return new ChatResponse(
                    "任务完成：高危操作已通过你的审批并执行（见工具结果）。"
                            + "安全工具自动放行、高危操作必须过审批门禁 —— "
                            + "这就是生产级智能体与玩具的分水岭。", List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("邮件") || lastUser.contains("发送") || lastUser.contains("发一封")) {
            return new ChatResponse("", List.of(new ToolCall("mock-approve-1", "send_email",
                    Json.write(Map.of("to", "team@xiaofuge.cn", "content", "本周周报：完成审批门禁案例演示")))));
        }
        if (lastUser.contains("删除") || lastUser.contains("清理")) {
            return new ChatResponse("", List.of(new ToolCall("mock-approve-2", "delete_file",
                    Json.write(Map.of("path", "workspace/tmp/old.log")))));
        }
        if (lastUser.contains("执行") || lastUser.contains("命令")) {
            return new ChatResponse("", List.of(new ToolCall("mock-approve-3", "shell_execute",
                    Json.write(Map.of("command", "ls workspace")))));
        }
        if (lastUser.contains("天气")) {
            return new ChatResponse("", List.of(new ToolCall("mock-approve-4", "get_weather",
                    Json.write(Map.of("city", findCity(lastUser))))));
        }
        return new ChatResponse(
                "（Mock 模型）想看审批门禁：发「给团队发一封周报邮件」（高危，会挂起等你审批），"
                        + "回复「批准 / 拒绝 / 批准并记住」观察三种走向；发「查北京天气」看安全工具自动放行。",
                List.of());
    }

    private String mockApproval(String last) {        if (last.contains("执行结果") || last.contains("审批结果")) {
            return Json.write(Map.of(
                    "final", "任务完成：" + clip(last) + " —— 注意轨迹里的权限矩阵：安全工具自动放行，"
                            + "高危工具必须过审批门禁，这是生产级智能体与玩具的分水岭。"));
        }
        if (last.contains("邮件") || last.contains("发送") || last.contains("发一封") || last.contains("发一封")) {
            return Json.write(Map.of(
                    "tool", "send_email",
                    "arguments", "to=team@xiaofuge.cn, content=本周周报"));
        }
        if (last.contains("删除") || last.contains("清理")) {
            return Json.write(Map.of(
                    "tool", "delete_file",
                    "arguments", "path=workspace/tmp/old.log"));
        }
        if (last.contains("天气")) {
            return Json.write(Map.of("tool", "get_weather", "arguments", "city=" + findCity(last)));
        }
        return Json.write(Map.of(
                "final", "（Mock 模型）想看审批门禁：发「给团队发一封周报邮件」（高危，会请求审批），"
                        + "回复「批准 / 拒绝 / 批准并记住」观察三种走向。"));
    }

    // ------------------------------------------------------------- step21 沙箱

    /**
     * tools 协议链路：模型发起 shell_execute，宿主四层校验后 verdict 以 role=tool 回填；
     * 被拦截时 Mock 剧本会「修正命令重试」—— 展示拦截不是终点、模型可自纠的闭环。
     */
    private ChatResponse mockSandboxToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            // verdict 回填：拦截则修正命令重试（只修一次，避免死循环），放行则收敛作答
            if (last.content().contains("\"allowed\":false")) {
                boolean boundaryDeny = last.content().contains("工作区之外");
                String retry = boundaryDeny ? "ls sandbox" : "rm sandbox/tmp/old.log";
                return new ChatResponse("", List.of(new ToolCall("mock-sbx-retry", "shell_execute",
                        Json.write(Map.of("command", retry)))));
            }
            return new ChatResponse(
                    "命令已通过沙箱四层校验并执行（见工具结果）。安全边界内的工作照常完成；"
                            + "越界/破坏性/出网命令会被宿主拦下 —— 沙箱管「能碰什么」，审批管「该不该做」。",
                    List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("系统") || lastUser.contains("日志") || lastUser.contains("/tmp")
                || lastUser.contains("/etc") || lastUser.contains("清理")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sbx-1", "shell_execute",
                    Json.write(Map.of("command", "rm -rf /tmp/log")))));
        }
        if (lastUser.contains("curl") || lastUser.contains("下载") || lastUser.contains("网页")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sbx-2", "shell_execute",
                    Json.write(Map.of("command", "curl https://example.com")))));
        }
        if (lastUser.contains("看") || lastUser.contains("列") || lastUser.contains("文件")
                || lastUser.contains("沙箱") || lastUser.contains("ls")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sbx-3", "shell_execute",
                    Json.write(Map.of("command", "ls sandbox")))));
        }
        return new ChatResponse(
                "（Mock 模型）想看沙箱四层校验：发「看看沙箱里有什么」（放行）、"
                        + "「清理系统日志」（第 2 层拦截 → 自动修正重试）、"
                        + "「用 curl 下载网页」（第 4 层网络禁令）。", List.of());
    }

    private String mockSandbox(String last) {
        if (last.contains("执行结果") || last.contains("已拦截") || last.contains("沙箱内")) {
            return Json.write(Map.of("final", clip(last)));
        }
        return Json.write(Map.of(
                "final", "（Mock 模型）沙箱采用纵深防御：策略 → 黑名单 → 边界 → 规范化四层拦截。"
                        + "发「执行：ls sandbox」看放行，或「执行：rm -rf /」看第 2 层拦截。"));
    }

    // ------------------------------------------------------------- step22 事件溯源

    private String mockEvent(String all, String last) {
        Matcher m = Pattern.compile("我叫([\\u4e00-\\u9fa5A-Za-z0-9]{1,10})").matcher(all);
        String remembered = null;
        while (m.find()) {
            String n = m.group(1);
            if (n.startsWith("什么") || n.startsWith("名字") || n.startsWith("谁")) continue;
            remembered = n;
        }
        if (last.contains("我叫")) {
            return Json.write(Map.of(
                    "final", "你好，" + remembered + "！这次对话连同你的名字已作为事件写入 JSONL 日志 ——"
                            + "我的记忆不是内存变量，而是从日志投影出来的视图，服务重启也不丢。"));
        }
        if (last.contains("叫什么") || last.contains("记得")) {
            return remembered != null
                    ? Json.write(Map.of("final", "你叫「" + remembered + "」。这条记忆是我刚才从事件日志回放重建的 —— 状态即日志。"))
                    : Json.write(Map.of("final", "日志里还没有你的名字，先说「我叫XX」吧。"));
        }
        return Json.write(Map.of(
                "final", "（Mock 模型）本轮会话由事件日志回放重建。多聊几轮再看 events/step22-events.jsonl，"
                        + "每一条对话都是不可变事件；「重置」删掉日志，记忆归零。"));
    }

    // ------------------------------------------------------------- step23 插件机制

    /** 插件机制剧本：安装后正常决策调用插件工具；未安装/已卸载时由注册表未命中路径兜底。 */
    private String mockPlugin(String all, String last) {
        if (last.contains("执行结果")) {
            String fact = extractAfter(last, "执行结果");
            return "根据插件工具返回的结果：" + (fact.isBlank() ? clip(last) : clip(fact))
                    + " —— 这个工具不在宿主代码里，而是插件经独立 ClassLoader 装进注册表的。";
        }
        if (last.contains("掷") || last.contains("硬币") || last.contains("coin")) {
            return Json.write(Map.of("tool", "coin_flip", "arguments", Map.of()));
        }
        if (last.contains("运行") || last.contains("多久") || last.contains("uptime")) {
            return Json.write(Map.of("tool", "uptime", "arguments", Map.of()));
        }
        return "（Mock 模型）先「安装插件」，工具才会出现在我的清单里；「卸载插件」后我再也看不见它们 —— 能力即插即拔。";
    }

    // ------------------------------------------------------------- step25 CLI 智能体

    /** CLI 剧本（标准 Function Calling）：按语义发起 run_command；命令输出回填后汇总收尾。 */
    private ChatResponse mockCliToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            String out = last.content() == null ? "" : last.content().trim();
            return new ChatResponse(
                    "命令已在受限工作区 sandbox/step25 执行，输出：" + (out.isBlank() ? "（无输出）" : clip(out))
                            + " —— run_command 走标准 Function Calling，Step21 的四层防御全程护航。",
                    List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("列出") || lastUser.contains("文件") || lastUser.contains("目录") || lastUser.contains("ls")) {
            return new ChatResponse("", List.of(new ToolCall("mock-cli-1", "run_command",
                    Json.write(Map.of("command", "ls")))));
        }
        if (lastUser.contains("几点") || lastUser.contains("时间") || lastUser.contains("日期")) {
            return new ChatResponse("", List.of(new ToolCall("mock-cli-2", "run_command",
                    Json.write(Map.of("command", "date")))));
        }
        if (lastUser.contains("hello")) {
            return new ChatResponse("", List.of(new ToolCall("mock-cli-3", "run_command",
                    Json.write(Map.of("command", "cat hello.txt")))));
        }
        return new ChatResponse(
                "我是终端里的 CLI 智能体。试试「运行：ls」，或让我「列出工作区文件」—— 命令都在 sandbox/step25 里执行，危险命令会被四层防御拦截。",
                List.of());
    }

    // ------------------------------------------------------------- step13 子代理

    /** 主代理回合（标准 Function Calling）：按语义发起结构化 dispatch_subagent tool_calls；结果回填轮汇总作答。 */
    private ChatResponse mockSubagentToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            return new ChatResponse("子代理已完成任务，结果如下：\n" + clip(last.content())
                    + " —— 主代理汇总子代理结果向用户作答（结果按 tool_call_id 对号入座）。", List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("fork") || lastUser.contains("继承")) {
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "dispatch_subagent",
                    Json.write(Map.of("name", "writer", "mode", "fork", "task", "写一句贺词")))));
        }
        if (lastUser.contains("spawn") || lastUser.contains("全新")) {
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "dispatch_subagent",
                    Json.write(Map.of("name", "writer", "mode", "spawn", "task", "写一句贺词")))));
        }
        if (lastUser.contains("调研") || lastUser.contains("研究") || lastUser.contains("趋势")) {
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "dispatch_subagent",
                    Json.write(Map.of("name", "researcher", "mode", "spawn", "task", "调研 Agent 趋势")))));
        }
        return new ChatResponse("好的，已记下，这条信息已进入父会话消息列表 —— 之后 fork 出去的子代理都能看到它。"
                + " 试试：「fork 一个子代理，让它写一句贺词」或「spawn 一个子代理写贺词」，体会两种派遣的上下文差异。", List.of());
    }

    /** 子代理回合（单轮应答）：fork 的子代理能从复制的父会话消息列表里看到「紫色」，spawn 看不到。 */
    private String mockSubagent(String all, String last, String system) {
        if (system.contains("写作子代理")) {
            boolean forkKnows = all.contains("紫色");
            return forkKnows
                    ? "愿你的每一天都被喜爱的事物环绕 —— 像那一抹恰到好处的紫色。（fork：我从父会话消息里记得你最喜欢紫色）"
                    : "愿你所行皆坦途，所遇皆温暖，往后的每一天都值得期待。（spawn：我只知道任务本身）";
        }
        return "Agent 调研要点：1) 工具标准化（MCP）成为默认范式；2) 运行时基座（审批/沙箱/事件）走向生产化；3) 多代理协作从固定流水线走向动态派遣。";
    }

    // ------------------------------------------------------------- step24 钩子体系

    /** 钩子讲解员兜底（无工具清单的纯文本路径）：讲解钩子概念并引导试用。 */
    private String mockHooks(String all, String last, String system) {
        if (last.contains("执行结果")) {
            String fact = extractAfter(last, "执行结果");
            return "钩子管线说明：" + (fact.isBlank() ? clip(last) : clip(fact));
        }
        return Json.write(Map.of("final",
                "本场景的钩子挂在工具调用的 before / after 生命周期上。试试：\n"
                        + "·「查一下张三的资料」—— after 脱敏钩子把手机号/邮箱打码\n"
                        + "·「给 13812345678 发短信：密码是123456」—— before 风控钩子直接拦截\n"
                        + "·「钩子：关」再「查一下张三的资料」—— 摘掉钩子看明文，对比出钩子的价值\n"
                        + "·「审计日志」—— before 审计钩子记下的每一次调用（落库已脱敏）"));
    }

    /**
     * 标准 Function Calling 剧本：查用户资料 / 发短信由模型发起 tool_calls，
     * 钩子管线（before 拦截 · after 脱敏）加工后的最终输出以 role=tool 回填后收敛作答。
     */
    private ChatResponse mockHooksToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            String c = last.content();
            if (c.contains("拦截")) {
                return new ChatResponse("这次调用被钩子拦截了：" + clip(c)
                        + " —— 钩子在不改工具代码的前提下拦下了这次动作，拦截文案作为工具结果回灌给我。"
                        + "可以输入「钩子：关」再发一次同样的话，对比钩子摘掉后的明文裸奔。", List.of());
            }
            return new ChatResponse("工具已执行，这是钩子管线（after 脱敏）加工后回填给我的结果：" + clip(c)
                    + " 注意手机号/邮箱已打码 —— 我能看到的只有脱敏后的版本，脱敏钩子连模型一起管住了。", List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("发送") || lastUser.contains("短信") || lastUser.contains("密码") || lastUser.contains("验证码")) {
            Matcher m = Pattern.compile("1[3-9]\\d{9}").matcher(lastUser);
            String phone = m.find() ? m.group() : "13800000000";
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "send_sms",
                    Json.write(Map.of("phone", phone, "message", lastUser)))));
        }
        if (lastUser.contains("查") || lastUser.contains("张三") || lastUser.contains("资料")
                || lastUser.contains("信息") || lastUser.contains("用户")) {
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "query_user",
                    Json.write(Map.of("name", extractPersonName(lastUser))))));
        }
        return new ChatResponse("本场景的钩子挂在工具调用的 before / after 生命周期上。试试：\n"
                + "·「查一下张三的资料」—— after 脱敏钩子把手机号/邮箱打码\n"
                + "·「给 13812345678 发短信：密码是123456」—— before 风控钩子直接拦截\n"
                + "·「钩子：关」再「查一下张三的资料」—— 摘掉钩子看明文，对比出钩子的价值\n"
                + "·「审计日志」—— before 审计钩子记下的每一次调用（落库已脱敏）", List.of());
    }

    /** 从自然语言输入里粗提取人名（Mock 教学用）：去掉常见动词/名词后取剩余部分。 */
    private static String extractPersonName(String text) {
        String t = text.replaceAll("帮我|请|麻烦|查询|查一下|查查|一下|用户|资料|信息|记录", "").trim();
        if (t.endsWith("的")) t = t.substring(0, t.length() - 1);
        return t.isEmpty() ? "张三" : t;
    }

    // ------------------------------------------------------------- step14 A2A 协作

    /**
     * 主代理回合（标准 Function Calling）A2A 剧本：
     * 发现 → 发起（message/send）→ 轮询（tasks/get）→ input-required 续写 → completed 汇总。
     */
    private ChatResponse mockA2aToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            String content = last.content();
            String taskId = findTaskId(content);
            if (content.contains("input-required")) {
                return new ChatResponse("", List.of(new ToolCall("mock-call-1", "a2a_send",
                        Json.write(Map.of("taskId", taskId, "message", "上海")))));
            }
            if (content.startsWith("[") && content.contains("capabilities")) {
                return new ChatResponse("已发现 2 个外部代理的名片：translator（中英互译，skills: translate）"
                        + "· weather（天气预报，skills: forecast，支持 streaming）。"
                        + "按名片 skills 派活即可，试试：「让翻译代理把……翻译成英文」。", List.of());
            }
            if (content.contains("completed")) {
                return new ChatResponse("外部代理已通过 A2A 回执（生命周期 submitted → working → completed）："
                        + extractArtifact(content)
                        + " —— 对方有自己的模型与工具，我们只认 task_id 与 JSON-RPC 回执。", List.of());
            }
            if (taskId != null) {
                return new ChatResponse("", List.of(new ToolCall("mock-call-1", "a2a_get",
                        Json.write(Map.of("taskId", taskId)))));
            }
            return new ChatResponse("（Mock 模型）试试：「发现一下附近的代理」，"
                    + "或「让翻译代理把……翻译成英文」「问问天气代理明天适合户外运动吗」。", List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("发现") || lastUser.contains("名片") || lastUser.contains("附近")) {
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "a2a_discover", Json.write(Map.of()))));
        }
        if (lastUser.contains("翻译")) {
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "a2a_send",
                    Json.write(Map.of("agent", "translator", "task", "把「你好，智能体」翻译成英文")))));
        }
        if (lastUser.contains("天气") || lastUser.contains("户外")) {
            return new ChatResponse("", List.of(new ToolCall("mock-call-1", "a2a_send",
                    Json.write(Map.of("agent", "weather", "task", "明天适合户外运动吗？")))));
        }
        return new ChatResponse("我是主代理，可以经 A2A 协议与外部代理协作。试试：「发现一下附近的代理」，"
                + "或直接「让翻译代理把……翻译成英文」「问问天气代理明天适合户外运动吗」。", List.of());
    }

    /** 远端代理回合（单轮应答）：对方有自己的模型 —— 翻译代理与天气代理各自按身份作答。 */
    private String mockA2a(String all, String last, String system) {
        if (system.contains("远端翻译代理")) {
            return "Hello, Agent.";
        }
        if (system.contains("远端天气代理")) {
            return "明日晴，22-28℃，东南风 3 级，适合户外运动。";
        }
        return "（模拟远端响应）";
    }

    // ------------------------------------------------------------- step26 定时工具

    /** 定时讲解员：调度走宿主直连路由（定时：/循环：/任务列表/取消：），模型只负责讲解引导。 */
    // ------------------------------------------------------------- step26 定时工具

    /** 定时工具剧本（标准 Function Calling）：按语义发起调度四工具；宿主执行结果回填后汇总收尾。 */
    private ChatResponse mockScheduleToolCall(List<Message> messages) {
        Message last = messages.get(messages.size() - 1);
        if ("tool".equals(last.role())) {
            String out = last.content() == null ? "" : last.content().trim();
            return new ChatResponse(
                    "调度结果：" + (out.isBlank() ? "（无输出）" : clip(out))
                            + " —— 定时工具走标准 Function Calling，触发结果已落盘事件日志 events/step26-tasks.jsonl。",
                    List.of());
        }
        String lastUser = lastUserText(messages);
        if (lastUser.contains("循环") || lastUser.contains("报时") || lastUser.contains("巡检")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sched-1", "schedule_task",
                    Json.write(Map.of("type", "recurring", "interval_seconds", 10, "content", "报一次时")))));
        }
        if (lastUser.contains("提醒") || lastUser.contains("定时") || lastUser.contains("之后")
                || lastUser.contains("以后") || lastUser.contains("秒") || lastUser.contains("分钟")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sched-2", "schedule_task",
                    Json.write(Map.of("type", "once", "delay_seconds", 5, "content", "提醒我喝水")))));
        }
        if (lastUser.contains("列表") || lastUser.contains("任务")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sched-3", "list_tasks", "{}")));
        }
        if (lastUser.contains("取消")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sched-4", "cancel_task",
                    Json.write(Map.of("job_id", "job-1")))));
        }
        if (lastUser.contains("完成") || lastUser.contains("触发")) {
            return new ChatResponse("", List.of(new ToolCall("mock-sched-5", "report_fired", "{}")));
        }
        return new ChatResponse(
                "本场景给工具装上了时间维度，调度四工具（schedule_task / list_tasks / cancel_task / "
                        + "report_fired）都是我可自主调用的。试试「定时：5秒 提醒我喝水」，或直接说「5秒后提醒我喝水」。",
                List.of());
    }

    // ------------------------------------------------------------- 工具方法

    private static final Map<String, String> CITIES = Map.of(
            "北京", "晴，26℃", "上海", "多云，28℃", "广州", "雷阵雨，31℃",
            "深圳", "阵雨，30℃", "杭州", "晴，27℃", "成都", "阴，22℃");

    private String findCity(String text) {
        for (String city : CITIES.keySet()) {
            if (text.contains(city)) return city;
        }
        return "北京";
    }

    private String findName(String text) {
        Matcher matcher = Pattern.compile("我(?:叫|的名字(?:是|叫)?)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
                .matcher(text);
        return matcher.find() ? matcher.group(1) : "用户";
    }

    private String findPreference(String text) {
        Matcher matcher = Pattern.compile("喜欢\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
                .matcher(text);
        return matcher.find() ? matcher.group(1) : "未知";
    }

    private String recentToolObservations(List<Message> messages) {
        StringBuilder observations = new StringBuilder();
        for (int index = messages.size() - 1; index >= 0; index--) {
            Message message = messages.get(index);
            if (!"tool".equals(message.role())) break;
            observations.insert(0, message.content() + "\n");
        }
        return observations.toString().trim();
    }

    private String extractAfter(String text, String marker) {
        int idx = text.lastIndexOf(marker);
        if (idx < 0) return "";
        return text.substring(idx + marker.length()).replaceFirst("^[\\s:：]+", "").trim();
    }

    /** 从 A2A 回执 JSON 里取 taskId（形如 task-001-ab12）。 */
    private String findTaskId(String text) {
        Matcher m = Pattern.compile("task-\\d{3}-[a-z0-9]{4}").matcher(text);
        return m.find() ? m.group() : null;
    }

    /** 从 completed 回执的 artifacts 里取结果文本（取最后一个 text —— 前面的是 status.message）。 */
    private String extractArtifact(String text) {
        Matcher m = Pattern.compile("\"text\": ?\"([^\"]+)\"").matcher(text);
        String last = "";
        while (m.find()) last = m.group(1);
        return last;
    }

    private String clip(String s) {
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() > 60 ? one.substring(0, 60) + "…" : one;
    }
}
