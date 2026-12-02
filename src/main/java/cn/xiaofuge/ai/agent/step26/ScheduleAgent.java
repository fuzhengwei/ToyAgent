package cn.xiaofuge.ai.agent.step26;

import cn.xiaofuge.ai.agent.Agent;
import cn.xiaofuge.ai.llm.ChatModel;
import cn.xiaofuge.ai.llm.ChatResponse;
import cn.xiaofuge.ai.llm.Json;
import cn.xiaofuge.ai.llm.Message;
import cn.xiaofuge.ai.llm.ToolCall;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step26 · 定时工具 —— 给智能体装上「时间维度」的行动能力
 * （对应 deepseek-harness-java 的 domain/tool/schedule 定时工具子域）。
 * <p>
 * 之前的工具都是<strong>即时</strong>的：调用 → 执行 → 返回。定时工具把「什么时候做」
 * 也变成模型的决策对象 —— 调度四能力以<strong>标准 Function Calling 工具</strong>声明给模型：
 * <ul>
 *   <li>{@code schedule_task}：一次性（delay_seconds 后触发）/ 循环（每 interval_seconds 触发）；</li>
 *   <li>{@code list_tasks}：列出在册任务与状态；</li>
 *   <li>{@code cancel_task}：按 job_id 取消；</li>
 *   <li>{@code report_fired}：回看已触发历史（从事件日志读回）。</li>
 * </ul>
 * 「定时：5秒 …」等本地指令保留为<strong>确定性短路</strong>（不经模型，直接演示调度器）。
 * <p>
 * 关键工程点：<b>HTTP 请求已经返回，任务却在未来执行</b> —— 所以触发结果不能塞进本次响应，
 * 要落盘（events/step26-tasks.jsonl，append-only 事件溯源，呼应 Step22），
 * {@code report_fired} 从事件日志读回汇报。这也是生产提醒/巡检类 Agent 的最小雏形。
 * <p>
 * 试试本场景的对话：
 * <pre>
 *   5秒后提醒我喝水            —— 模型自主调用 schedule_task（自然语言即可）
 *   定时：5秒 提醒我喝水        —— 本地指令短路，直接注册拿到 job_id
 *   任务列表                    —— 看 pending / 已触发次数
 *   循环：每10秒 报一次时        —— 周期任务，触发次数持续增长
 *   取消：job-2                 —— 摘掉循环任务
 *   完成了什么                  —— 从事件日志读回已触发历史
 * </pre>
 */
public interface ScheduleAgent extends Agent {

    class Impl implements ScheduleAgent {

        private final ChatModel model;
        private final List<Map<String, Object>> lastTrace = new ArrayList<>();

        /** 调度池：守护线程 —— 宿主退出即消亡，教学足够（生产用持久化调度器/延时队列）。 */
        private final ScheduledExecutorService pool =
                Executors.newScheduledThreadPool(1, r -> {
                    Thread t = new Thread(r, "step26-scheduler");
                    t.setDaemon(true);
                    return t;
                });

        private record Job(String id, String type, String content, long period,
                           ScheduledFuture<?> future, AtomicInteger fired) {}
        /** 在册任务（并发容器：调度线程的 fire 会更新计数，HTTP 线程读写列表）。 */
        private final Map<String, Job> jobs = new ConcurrentHashMap<>();
        /** 触发历史唯一事实源：append-only JSONL 事件日志（事件溯源）。 */
        private final Path eventFile = Path.of("events", "step26-tasks.jsonl");
        private final AtomicInteger seq = new AtomicInteger();

        public Impl(ChatModel model) {
            this.model = model;
        }

        @Override
        public String name() {
            return "Step26 · 定时工具（schedule_task/list/cancel/report · 触发结果事件落盘）";
        }

        @Override
        public String chat(String input) {
            lastTrace.clear();

            // —— 本地指令（确定性短路，不经模型，直接演示调度器） ——
            Matcher once = Pattern.compile("定时[：:](\\d+)\\s*秒\\s*(.*)").matcher(input);
            if (once.matches()) {
                return scheduleOnce(Long.parseLong(once.group(1)), once.group(2).trim());
            }
            Matcher loop = Pattern.compile("循环[：:]\\s*每(\\d+)\\s*秒\\s*(.*)").matcher(input);
            if (loop.matches()) {
                return scheduleRecurring(Long.parseLong(loop.group(1)), loop.group(2).trim());
            }
            if (input.contains("任务列表")) {
                return listJobs();
            }
            if (input.startsWith("取消：") || input.startsWith("取消:")) {
                return cancel(input.substring(3).trim());
            }
            if (input.contains("完成了什么") || input.contains("已触发")) {
                return reportFired();
            }

            // —— 普通对话 → 标准 Function Calling：模型自主决策创建/查询/取消任务 ——
            List<Message> messages = new ArrayList<>();
            messages.add(Message.system(SYSTEM_PROMPT));
            messages.add(Message.user(input));

            for (int round = 1; round <= 3; round++) {
                ChatResponse resp;
                try {
                    resp = model.chat(messages, TOOLS);
                } catch (Exception e) {
                    lastTrace.add(Map.of("type", "final", "label", "模型调用失败",
                            "detail", "第 " + round + " 轮: " + e.getMessage()));
                    return "（模型调用失败：" + e.getMessage() + "，请检查模型网关后重试）";
                }

                if (resp.hasToolCalls()) {
                    messages.add(Message.assistantToolCalls(resp.toolCalls()));
                    for (ToolCall call : resp.toolCalls()) {
                        lastTrace.add(Map.of("type", "action", "label", "模型调用 " + call.name(),
                                "detail", call.argumentsJson() == null ? "" : call.argumentsJson()));
                        messages.add(Message.tool(call.id(), dispatch(call)));
                    }
                    continue;
                }

                String answer = resp.content();
                if (answer == null || answer.isBlank()) {
                    lastTrace.add(Map.of("type", "final", "label", "模型空响应",
                            "detail", "第 " + round + " 轮网关未返回内容"));
                    return "（模型未返回内容，请检查模型网关后重试）";
                }
                lastTrace.add(Map.of("type", "final", "label", "最终回答",
                        "detail", "定时工具：模型自主完成调度决策"));
                return answer.trim();
            }
            lastTrace.add(Map.of("type", "final", "label", "保险丝熔断",
                    "detail", "已达最大轮数（3 轮 = 最多 2 次工具调用），循环终止"));
            return "已达最大轮数，循环终止。";
        }

        // ---------------------------------------------------------------- 调度四工具（标准 Function Calling）

        /** 调度四能力以 JSON Schema 声明给模型 —— 「什么时候做」第一次成为模型的决策对象。 */
        private static final List<Map<String, Object>> TOOLS = List.of(
                tool("schedule_task",
                        "创建定时任务。type=once 为一次性（delay_seconds 秒后触发一次）；"
                                + "type=recurring 为循环（每 interval_seconds 秒触发一次）。时间单位一律是秒。",
                        Map.of(
                                "type", Map.of("type", "string",
                                        "enum", List.of("once", "recurring"),
                                        "description", "once=一次性 / recurring=循环"),
                                "delay_seconds", Map.of("type", "integer",
                                        "description", "一次性任务的延迟秒数（type=once 时必填）"),
                                "interval_seconds", Map.of("type", "integer",
                                        "description", "循环任务的间隔秒数（type=recurring 时必填）"),
                                "content", Map.of("type", "string",
                                        "description", "到点要执行/提醒的内容")),
                        List.of("type", "content")),
                tool("list_tasks", "列出当前在册的定时任务及其状态", Map.of(), List.of()),
                tool("cancel_task", "按 job_id 取消一个定时任务",
                        Map.of("job_id", Map.of("type", "string", "description", "任务 ID，如 job-1")),
                        List.of("job_id")),
                tool("report_fired", "回看已触发任务的历史记录（从事件日志读回）", Map.of(), List.of()));

        private static Map<String, Object> tool(String name, String desc,
                                                Map<String, Object> props, List<String> required) {
            return Map.of("type", "function",
                    "function", Map.of(
                            "name", name,
                            "description", desc,
                            "parameters", Map.of(
                                    "type", "object",
                                    "properties", props,
                                    "required", required)));
        }

        /** 通配 Map 取串的助手（Map&lt;?,?&gt; 上 getOrDefault 因捕获类型不可用）。 */
        private static String s(Map<?, ?> m, String key, String def) {
            Object v = m.get(key);
            return v == null ? def : String.valueOf(v);
        }

        /** 结构化工具调用分发：按 name 路由到对应调度能力。 */
        private String dispatch(ToolCall call) {
            try {
                Map<?, ?> args = call.argumentsJson() == null || call.argumentsJson().isBlank()
                        ? Map.of() : (Map<?, ?>) Json.parse(call.argumentsJson());
                return switch (call.name()) {
                    case "schedule_task" -> schedule(args);
                    case "list_tasks" -> listJobs();
                    case "cancel_task" -> cancel(s(args, "job_id", ""));
                    case "report_fired" -> reportFired();
                    default -> "未知工具 " + call.name();
                };
            } catch (Exception e) {
                return "工具参数解析失败: " + e.getMessage();
            }
        }

        /** schedule_task 入口：参数校验（类型/秒数/内容）后路由到一次性或循环调度。 */
        private String schedule(Map<?, ?> args) {
            String type = s(args, "type", "once");
            String content = s(args, "content", "");
            if (content.isBlank() || "null".equals(content)) return "缺少任务内容 content";
            String secondsKey = "recurring".equals(type) ? "interval_seconds" : "delay_seconds";
            long seconds;
            try {
                seconds = Long.parseLong(String.valueOf(args.get(secondsKey)));
            } catch (Exception e) {
                return "缺少秒数参数 " + secondsKey + "（时间单位一律是秒）";
            }
            if (seconds < 1) return "秒数必须 ≥ 1";
            if (seconds > 30L * 24 * 60 * 60) return "秒数过大（上限 30 天）";
            return "recurring".equals(type)
                    ? scheduleRecurring(seconds, content)
                    : scheduleOnce(seconds, content);
        }

        /** 一次性调度：schedule + delay，到点执行 → 落盘事件。 */
        private String scheduleOnce(long delaySeconds, String content) {
            String id = "job-" + seq.incrementAndGet();
            ScheduledFuture<?> f = pool.schedule(() -> fire(id, content), delaySeconds, TimeUnit.SECONDS);
            jobs.put(id, new Job(id, "一次性", content, delaySeconds, f, new AtomicInteger()));
            lastTrace.add(Map.of("type", "action", "label", "schedule_task · 一次性注册",
                    "detail", id + "：" + delaySeconds + " 秒后执行「" + content + "」"));
            lastTrace.add(Map.of("type", "thought", "label", "异步语义",
                    "detail", "本次 HTTP 响应立即返回；任务在未来由调度线程执行，结果落盘 events/step26-tasks.jsonl"));
            return "⏰ 已注册一次性任务 " + id + "：" + delaySeconds + " 秒后「" + content + "」\n"
                    + "本次请求已返回，任务到点后在后台执行并记录 —— 稍后问「完成了什么」看结果。";
        }

        /** 循环调度：scheduleAtFixedRate（首延迟 = 周期），触发次数持续累计。 */
        private String scheduleRecurring(long intervalSeconds, String content) {
            String id = "job-" + seq.incrementAndGet();
            ScheduledFuture<?> f = pool.scheduleAtFixedRate(() -> fire(id, content),
                    intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
            jobs.put(id, new Job(id, "循环", content, intervalSeconds, f, new AtomicInteger()));
            lastTrace.add(Map.of("type", "action", "label", "schedule_task · 循环注册",
                    "detail", id + "：每 " + intervalSeconds + " 秒执行「" + content + "」（首次延迟 = 周期）"));
            return "🔁 已注册循环任务 " + id + "：每 " + intervalSeconds + " 秒「" + content + "」\n"
                    + "问「任务列表」看触发次数，问「完成了什么」看已触发内容，不需要时「取消：" + id + "」。";
        }

        /** 调度线程回调：更新触发计数 + 落盘事件（append-only JSONL，事件溯源）。 */
        private void fire(String id, String content) {
            Job j = jobs.get(id);
            if (j != null) j.fired().incrementAndGet();
            String time = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
            try {
                Files.createDirectories(eventFile.getParent());
                // 经 Json.write 编码：content 含引号/换行也不会破坏 JSONL 结构
                Files.writeString(eventFile,
                        Json.write(Map.of("time", time, "job", id, "content", content)) + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                System.err.println("[ToyAgent] 事件落盘失败: " + e.getMessage());
            }
        }

        private String listJobs() {
            StringBuilder sb = new StringBuilder("📋 定时任务：\n");
            for (Job j : jobs.values()) {
                String status;
                if (j.future().isCancelled()) status = "已取消";
                else if (j.future().isDone()) status = "已完成";
                else status = j.type().equals("循环")
                        ? "循环中 · 已触发 " + j.fired().get() + " 次"
                        : "pending";
                String period = j.type().equals("循环")
                        ? "每 " + j.period() + " 秒"
                        : "延迟 " + j.period() + " 秒";
                sb.append("  ").append(j.id()).append(" · ").append(j.type())
                        .append(" · ").append(period).append(" · 「").append(j.content())
                        .append("」 · ").append(status).append("\n");
            }
            lastTrace.add(Map.of("type", "observation", "label", "任务列表",
                    "detail", jobs.size() + " 个任务在册"));
            return sb.toString().stripTrailing();
        }

        private String cancel(String id) {
            Job j = jobs.get(id);
            if (j == null) return "没有任务 " + id + "。在册：" + jobs.keySet();
            j.future().cancel(false);
            lastTrace.add(Map.of("type", "guard", "label", "cancel_task · 取消",
                    "detail", id + " 已停止（在册保留，状态 已取消）"));
            return "🚫 已取消 " + id + "（「" + j.content() + "」不再触发）。";
        }

        /** 事件溯源的兑现：从事件日志读回已触发历史（重启也不丢）。 */
        private String reportFired() {
            StringBuilder sb = new StringBuilder("✅ 已触发的任务（事件日志 " + eventFile + "，append-only）：\n");
            int count = 0;
            if (Files.exists(eventFile)) {
                try {
                    for (String line : Files.readAllLines(eventFile)) {
                        if (line.isBlank()) continue;
                        try {
                            Map<?, ?> e = (Map<?, ?>) Json.parse(line);
                            sb.append("  ").append(e.get("time")).append("  [").append(e.get("job"))
                                    .append("] ").append(e.get("content")).append("\n");
                            count++;
                        } catch (Exception ignored) {
                        }
                    }
                } catch (IOException ignored) {
                }
            }
            if (count == 0) sb.append("（暂无 —— 注册一个「定时：5秒 提醒我喝水」再来看看）");
            lastTrace.add(Map.of("type", "observation", "label", "已触发任务汇报",
                    "detail", count == 0 ? "暂无触发记录" : count + " 条，从 " + eventFile + " 读回"));
            return sb.toString().stripTrailing();
        }

        private static final String SYSTEM_PROMPT = """
                你是 ToyAgent 的定时工具助手，具备真实的调度能力：创建一次性/循环定时任务、
                查看任务列表、取消任务、回看已触发历史。时间单位一律是秒；
                用户说「每天 9 点」这类复杂周期时，先换算成秒，超出秒级能力就如实说明边界。
                拿到工具结果后若足以回答用户，请直接用自然语言作答，不要连续发起命令。""";

        @Override
        public void reset() {
            jobs.values().forEach(j -> j.future().cancel(false));
            jobs.clear();
        }

        @Override
        public List<Map<String, Object>> trace() {
            return List.copyOf(lastTrace);
        }
    }

    /**
     * 本地直接测试入口（两种模式）：
     * <pre>
     *   java -cp target/classes cn.xiaofuge.ai.agent.step26.ScheduleAgent 5秒后提醒我喝水
     *       —— 带参数：只执行这一条输入（课堂单点演示），并打印决策轨迹；
     *   java -cp target/classes cn.xiaofuge.ai.agent.step26.ScheduleAgent
     *       —— 不带参数：跑全场景演示脚本，覆盖调度四能力的模型路径与本地短路路径。
     * </pre>
     */
    public static void main(String[] args) {
        cn.xiaofuge.ai.llm.ChatModel model = cn.xiaofuge.ai.llm.Models.openAiOrNull();
        if (model == null) {
            model = cn.xiaofuge.ai.llm.Models.mock("step26");
            System.out.println("[模型] 未配置真实模型，使用 Mock 演示。");
        } else {
            // 真实模型不可用（网关 5xx 等）时逐次回落 Mock，保证演示始终可跑通（同 step24）
            cn.xiaofuge.ai.llm.ChatModel real = model;
            cn.xiaofuge.ai.llm.ChatModel fallback = cn.xiaofuge.ai.llm.Models.mock("step26");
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
                public ChatResponse chat(List<Message> messages, List<Map<String, Object>> tools) {
                    try {
                        return real.chat(messages, tools);
                    } catch (Exception e) {
                        System.out.println("[模型] 真实模型不可用（" + e.getMessage() + "），本次回落 Mock。");
                        return fallback.chat(messages, tools);
                    }
                }
            };
        }
        Impl agent = new Impl(model);

        // 带参数：单条输入模式（方便课堂单点演示某个能力）
        if (args.length > 0) {
            String input = String.join(" ", args);
            System.out.println("[输入] " + input);
            System.out.println("[输出] " + agent.chat(input));
            printTrace(agent);
            agent.reset();
            return;
        }

        // 不带参数：全场景演示 —— 调度四能力（模型 FC 路径）+ 本地短路路径 + 异步触发回看
        String[][] script = {
                {"每2秒报一次时", "① 自然语言循环任务：模型自主调用 schedule_task(type=recurring) → job-1"},
                {"3秒后提醒我喝水", "② 自然语言一次性任务：模型自主调用 schedule_task(type=once) → job-2"},
        };
        System.out.println("======== Step26 定时工具 · 全场景演示 ========");
        for (String[] step : script) {
            System.out.println("\n[场景] " + step[1]);
            System.out.println("[输入] " + step[0]);
            System.out.println("[输出] " + agent.chat(step[0]));
            printTrace(agent);
        }

        // 关键看点：本次程序早已返回，任务在未来触发 —— 等待足够长时间让两类任务都到点
        System.out.println("\n[等待] 12 秒：一次性任务到点、循环任务至少触发一次……（响应早已返回，这就是「异步语义」）");
        try {
            Thread.sleep(12_000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        String[][] script2 = {
                {"现在都有哪些任务在跑？", "③ list_tasks：模型调用查看在册任务与已触发次数"},
                {"已经触发的任务都有哪些？", "④ report_fired：从事件日志 events/step26-tasks.jsonl 读回历史"},
                {"取消 job-1 这个循环任务", "⑤ cancel_task：模型按 job_id 摘掉循环任务"},
                {"看看任务列表", "⑥ 本地指令短路：复查状态 —— job-1 已取消、触发数定格"},
                {"定时：2秒 讲个冷笑话", "⑦ 本地指令短路：不经模型直接注册（确定性路径，省 token）"},
                {"随便聊聊你能干什么", "⑧ 纯对话：无需调度时模型直接回答，不碰工具"},
        };
        for (String[] step : script2) {
            System.out.println("\n[场景] " + step[1]);
            System.out.println("[输入] " + step[0]);
            System.out.println("[输出] " + agent.chat(step[0]));
            printTrace(agent);
        }

        System.out.println("\n[提示] 事件日志在 events/step26-tasks.jsonl（append-only），跨运行累积；cat 一下能看到全部触发记录。");
        agent.reset();
    }

    /** 打印一次 chat 的决策轨迹（模型每轮做了什么、调了哪个工具、结果如何）。 */
    private static void printTrace(Impl agent) {
        System.out.println("[轨迹]");
        for (Map<String, Object> step : agent.trace()) {
            System.out.println("  · " + step.get("label") + " —— " + step.get("detail"));
        }
    }
}
