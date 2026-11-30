package cn.xiaofuge.ai.agent.step23;

import cn.xiaofuge.ai.agent.Agent;
import cn.xiaofuge.ai.llm.ChatModel;
import cn.xiaofuge.ai.llm.Json;
import cn.xiaofuge.ai.llm.Message;
import cn.xiaofuge.ai.agent.step11.ToolDefinition;
import cn.xiaofuge.ai.agent.step11.ToolRegistry;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;

/**
 * Step23 · 插件机制 —— 把「一批工具」打包成可安装、可卸载的插件。
 * <p>
 * 与 Step11 的关系：Step11 解决「工具怎么注册」，本步解决「工具从哪来」——
 * 插件是工具的动态载体：安装插件 = 批量注册，卸载插件 = 批量调用 disposer。
 * 对应 deepseek-harness-java 的 JavaPluginLoader + PluginToolBridgeService。
 * <p>
 * 五个关键设计（与 dsh-java 一一对应）：
 * <ol>
 *   <li>契约 SPI：{@link AgentPlugin} 接口（id/onStart/onStop/tools），等价 dsh-java 的 JavaHarnessPlugin + PluginManifest；
 *       入口类与版本从 plugin.properties 清单<b>实际读取</b>，不硬编码；</li>
 *   <li>隔离加载：释放到 plugins/ 的类文件<b>保留完整包目录结构</b>，由 {@link Impl.ChildFirstClassLoader}
 *       以 child-first（自优先）策略加载——插件自己的类只从 plugins/ 目录来；
 *       JDK 类与契约类（AgentPlugin/ToolDefinition）回落宿主，保证 instanceof 语义一致。
 *       卸载 close() 后，插件类只被这个已关闭的 loader 引用，才真正可被 GC 回收；</li>
 *   <li>生命周期：install → onStart → 收集工具 → 批量注册 →（卸载）批量注销 → onStop → close；
 *       注册中途失败会回滚已注册项；支持多插件共存（按 pluginId 归档）；</li>
 *   <li>工具桥接：插件的 ToolDefinition 注册进 {@link ToolRegistry}，模型立即「看见」——
 *       注册项的 disposer 按 pluginId 归档，即 dsh-java 的 PluginToolBridgeService.pluginDisposers；
 *       模型给出的 arguments 会<b>真实传入</b> execute()，不再丢弃；</li>
 *   <li>对话循环：最多 {@value Impl#MAX_ROUNDS} 轮；每轮要么执行工具并把观察结果喂回，
 *       要么以自然语言作答——即使最后一轮仍在调工具，也会把结果带出来，不再「吞掉」终答。</li>
 * </ol>
 * 试试本场景的本地指令：
 * <pre>
 *   java …PluginAgent       —— 无参数自动串演七幕完整生命周期（安装 → 清单 → 调用 → 卸载 → 未命中）
 *   安装插件                —— 释放插件包（含包目录）→ 读清单 → child-first 隔离加载 → 批量注册 2 个工具
 *   查看工具清单            —— 注册表当前内容（模型看到的清单）
 *   掷三次硬币 / 运行多久了  —— 调用插件带来的工具，参数会真实传入 execute()
 *   卸载插件                —— 批量注销 + onStop + 关闭 ClassLoader
 *   再看看工具清单          —— 插件工具已消失，宿主回到零工具
 * </pre>
 */
public interface PluginAgent extends Agent {

    /**
     * 插件契约：插件作者唯一需要实现的东西（dsh-java 的 JavaHarnessPlugin 简化版）。
     */
    interface AgentPlugin {
        /**
         * 插件唯一标识，卸载时靠它批量回收注册项。
         */
        String id();

        /**
         * 插件版本。
         */
        String version();

        /**
         * 生命周期：安装/激活后由宿主调用一次。
         */
        default void onStart() {
        }

        /**
         * 生命周期：卸载前由宿主调用一次，释放插件自有资源。
         */
        default void onStop() {
        }

        /**
         * 插件带来的工具：宿主逐个注册进 ToolRegistry。
         */
        List<ToolDefinition> tools();
    }

    class Impl implements PluginAgent {

        private static final Path PLUGIN_DIR = Path.of("plugins", "step23");
        /**
         * 演示插件的全部类文件：宿主把它们释放到 plugins/ 目录（保留包路径），模拟用户「放入插件包」。
         */
        private static final String[] PLUGIN_CLASSES = {
                "cn/xiaofuge/ai/agent/step23/PluginAgent$TimePlugin.class",
                "cn/xiaofuge/ai/agent/step23/PluginAgent$TimePlugin$UptimeTool.class",
                "cn/xiaofuge/ai/agent/step23/PluginAgent$TimePlugin$CoinTool.class"};
        /**
         * 对话循环最大轮数：工具调用与最终回答之间的安全上限。
         */
        static final int MAX_ROUNDS = 3;

        private record Loaded(AgentPlugin plugin, URLClassLoader classLoader,
                              List<String> toolNames, List<Runnable> disposers) {
        }

        private final ChatModel model;
        private final ToolRegistry registry = new ToolRegistry();
        private final Instant startedAt = Instant.now();
        /**
         * 已安装插件：pluginId → 已加载实例与回收资源（支持多插件共存）。
         */
        private final Map<String, Loaded> installed = new LinkedHashMap<>();
        private final List<Map<String, Object>> lastTrace = new ArrayList<>();

        public Impl(ChatModel model) {
            this.model = model;
        }

        @Override
        public String name() {
            return "Step23 · 插件机制（ChildFirstClassLoader 隔离加载）";
        }

        @Override
        public String chat(String input) {
            lastTrace.clear();
            lastTrace.add(Map.of("type", "tool", "label", "注册表就绪",
                    "detail", "宿主内置 0 个工具 —— 能力全部由插件装进来（已安装 " + installed.size() + " 个插件）"));

            // ---- 本地指令 1：安装插件 ----
            if (input.contains("安装插件") || input.contains("装载插件")) {
                return install();
            }

            // ---- 本地指令 2：卸载插件 ----
            if (input.contains("卸载插件") || input.contains("移除插件")) {
                return uninstall();
            }

            // ---- 本地指令 3：查看工具清单 ----
            if (input.contains("查看工具") || input.contains("工具清单")) {
                String list = installed.isEmpty() ? "（无）" : String.join("、", installed.keySet());
                lastTrace.add(Map.of("type", "prompt", "label", "工具清单 promptCatalog()",
                        "detail", registry.isEmpty() ? "（注册表为空）" : registry.promptCatalog().trim()));
                return "已安装插件：" + list + "\n当前注册表共 " + registry.size() + " 个工具：\n"
                        + (registry.isEmpty() ? "（空）" : registry.promptCatalog())
                        + "\n插件注册的工具对模型完全透明 —— 它只看得到清单，不知道工具是内置的还是插件带来的。";
            }

            // ---- 常规对话：清单进提示词 → 模型决策 → 注册表执行（arguments 真实传入）----
            List<Message> messages = new ArrayList<>();
            messages.add(Message.system(SYSTEM_PROMPT_PREFIX + (registry.isEmpty() ? "（当前没有任何工具）" : registry.promptCatalog())
                    + "\n决策规则：\n- 需要工具时，只输出 JSON：{\"tool\": \"工具名\", \"arguments\": {}}\n"
                    + "- 不需要工具时，直接用自然语言回答，不要输出 JSON。"));
            messages.add(Message.user(input));

            String lastObservation = null;
            for (int round = 1; round <= MAX_ROUNDS; round++) {
                String raw = model.chat(messages).trim();
                Object decision = tryParse(raw);

                if (decision instanceof Map<?, ?> && Json.str(decision, "tool") != null) {
                    String toolName = Json.str(decision, "tool");
                    Map<String, Object> args = extractArgs(decision);
                    lastTrace.add(Map.of("type", "action", "label", "模型发起工具调用",
                            "detail", toolName + " " + Json.write(args)));

                    var tool = registry.lookup(toolName);
                    String result;
                    if (tool.isEmpty()) {
                        result = "未知工具: " + toolName + "（插件未安装，或已被卸载）";
                        lastTrace.add(Map.of("type", "guard", "label", "注册表未命中",
                                "detail", "卸载插件后其工具随之消失 —— 模型看不见，也调不到"));
                    } else {
                        try {
                            result = tool.get().execute(args);
                        } catch (Exception e) {
                            result = "工具执行失败: " + e.getMessage();
                        }
                        lastTrace.add(Map.of("type", "observation", "label", "注册表执行 " + toolName,
                                "detail", result));
                    }

                    messages.add(Message.assistant(raw));
                    messages.add(Message.user("工具 " + toolName + " 执行结果: " + result));
                    lastObservation = "工具 " + toolName + " → " + result;
                    continue;
                }

                lastTrace.add(Map.of("type", "final", "label", "最终回答",
                        "detail", "模型基于插件注册的工具完成决策"));
                return raw;
            }
            return "已达最大轮数（" + MAX_ROUNDS + "），循环终止。最后一次工具执行：" + lastObservation;
        }

        /**
         * 安装：释放插件包（保留包目录）→ 读清单 → child-first 隔离加载 → onStart → 收集工具 → 批量注册。
         */
        private String install() {
            try {
                // 1. 释放插件包（真实场景：用户下载 JAR 放入 plugins/ 目录）
                materializePluginPackage();
                lastTrace.add(Map.of("type", "tool", "label", "插件包落盘 " + PLUGIN_DIR,
                        "detail", "按完整包目录结构释放 " + PLUGIN_CLASSES.length + " 个类文件 + plugin.properties"
                                + "（entrypoint 声明入口类，等价 dsh-java 的 META-INF/plugin.yaml）"));

                // 2. 读取迷你清单：入口类、id、version 全部来自清单，不硬编码
                Properties manifest = readManifest();
                String entry = manifest.getProperty("entrypoint");
                if (entry == null || entry.isBlank()) {
                    return "清单缺少 entrypoint，无法定位插件入口类。";
                }

                // 3. child-first 隔离加载：插件类只从 plugins/ 目录来，JDK/契约类回落宿主
                if (installed.containsKey(manifest.getProperty("id"))) {
                    return "插件 " + manifest.getProperty("id") + " 已在运行，无需重复安装（可先「卸载插件」）。";
                }
                URLClassLoader cl = new ChildFirstClassLoader(PLUGIN_DIR.toUri().toURL(),
                        PluginAgent.class.getClassLoader());
                List<String> toolNames = new ArrayList<>();
                List<Runnable> disposers = new ArrayList<>();
                try {
                    Class<?> entryClass = Class.forName(entry, true, cl);
                    // 自校验：入口类的定义加载器必须是插件 loader 本身 —— 否则隔离失效
                    String loadedFrom = entryClass.getClassLoader() == cl
                            ? "plugins/ 目录（真隔离）" : "宿主 classpath（隔离失效！）";
                    AgentPlugin plugin = (AgentPlugin) entryClass.getDeclaredConstructor().newInstance();
                    plugin.onStart();
                    lastTrace.add(Map.of("type", "action", "label", "ChildFirstClassLoader 隔离加载",
                            "detail", "入口 " + entry + " 来自 " + loadedFrom
                                    + "，onStart() 已调用 —— 卸载 close() 后插件类才真正可被回收"));

                    // 4. 工具桥接：逐个注册，disposer 按 pluginId 归档（dsh-java: pluginDisposers）
                    for (ToolDefinition tool : plugin.tools()) {
                        disposers.add(registry.register(tool));
                        toolNames.add(tool.name());
                    }
                    lastTrace.add(Map.of("type", "observation", "label", "工具桥接 batch register",
                            "detail", toolNames + " 已注册进 ToolRegistry，disposers 按 pluginId 归档 —— 卸载即批量注销"));

                    installed.put(plugin.id(), new Loaded(plugin, cl, toolNames, disposers));
                    return "插件 " + plugin.id() + " v" + plugin.version() + " 安装成功（清单：id="
                            + manifest.getProperty("id") + ", version=" + manifest.getProperty("version")
                            + "），带来 " + toolNames.size() + " 个工具：\n" + registry.promptCatalog()
                            + "\n现在可以直接对话使用（如「掷三次硬币」「运行多久了」），模型自动看见新工具，参数会真实传入。";
                } catch (Exception e) {
                    // 回滚已注册的工具，再关闭加载器
                    disposers.forEach(Runnable::run);
                    closeQuietly(cl);
                    return "插件加载失败：" + e;
                }
            } catch (IOException e) {
                return "插件包落盘失败：" + e.getMessage();
            }
        }

        /**
         * 卸载：批量注销工具 → onStop → 关闭 ClassLoader。
         */
        private String uninstall() {
            if (installed.isEmpty()) {
                return "当前没有已安装的插件。先试试「安装插件」。";
            }
            StringBuilder sb = new StringBuilder();
            installed.forEach((id, loaded) -> {
                loaded.disposers().forEach(Runnable::run);
                loaded.plugin().onStop();
                closeQuietly(loaded.classLoader());
                lastTrace.add(Map.of("type", "guard", "label", "卸载 " + id,
                        "detail", loaded.toolNames() + " 已批量注销，onStop() 已调用，ClassLoader 已关闭"));
                sb.append(loaded.toolNames()).append(" ");
            });
            installed.clear();
            return "插件已卸载，工具 " + sb + "全部注销。注册表回到 " + registry.size()
                    + " 个工具 —— 插件机制的三步回收：批量 disposer → onStop → close ClassLoader。\n"
                    + "现在再让模型掷硬币，清单里已无此工具：Mock 剧本会硬调并触发「未知工具」守卫；"
                    + "真实模型可能直接凭空作答（幻觉）—— 概率性模型，正是确定性守卫存在的原因。卸载即消失。";
        }

        /**
         * 把类路径里的演示插件类释放到 plugins/ 目录 —— 保留完整包目录结构，并写入迷你清单。
         */
        private void materializePluginPackage() throws IOException {
            Files.createDirectories(PLUGIN_DIR);
            for (String cls : PLUGIN_CLASSES) {
                try (InputStream in = PluginAgent.class.getResourceAsStream("/" + cls)) {
                    if (in == null) throw new IOException("类资源缺失: " + cls);
                    Path target = PLUGIN_DIR.resolve(cls);
                    Files.createDirectories(target.getParent());
                    try (OutputStream out = Files.newOutputStream(target)) {
                        in.transferTo(out);
                    }
                }
            }
            Properties manifest = new Properties();
            manifest.setProperty("id", "time-plugin");
            manifest.setProperty("version", "1.0.0");
            manifest.setProperty("entrypoint", "cn.xiaofuge.ai.agent.step23.PluginAgent$TimePlugin");
            try (OutputStream out = Files.newOutputStream(PLUGIN_DIR.resolve("plugin.properties"))) {
                manifest.store(out, "mini plugin manifest (dsh-java 用 META-INF/plugin.yaml)");
            }
        }

        /**
         * 读取并解析 plugin.properties 清单。
         */
        private Properties readManifest() throws IOException {
            Properties manifest = new Properties();
            try (InputStream in = Files.newInputStream(PLUGIN_DIR.resolve("plugin.properties"))) {
                manifest.load(in);
            }
            return manifest;
        }

        /**
         * child-first（自优先）插件加载器 —— 真隔离的关键：
         * <ul>
         *   <li>插件自己的类：优先只从 plugins/ 目录 findClass，宿主 classpath 上即使有同名类也不走父加载器；</li>
         *   <li>JDK 类（java./javax./jdk./sun. 开头）：永远走父加载器，杜绝 JDK 类被插件篡改；</li>
         *   <li>其余（契约接口 AgentPlugin/ToolDefinition 等）：插件目录没有 → 回落宿主，
         *       保证插件实例 instanceof 宿主契约、能直接注册进 ToolRegistry。</li>
         * </ul>
         */
        private static final class ChildFirstClassLoader extends URLClassLoader {
            ChildFirstClassLoader(URL pluginDir, ClassLoader parent) {
                super(new URL[]{pluginDir}, parent);
            }

            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) {
                        if (name.startsWith("java.") || name.startsWith("javax.")
                                || name.startsWith("jdk.") || name.startsWith("sun.")) {
                            c = getParent().loadClass(name);            // JDK 类永远走父加载器
                        } else {
                            try {
                                c = findClass(name);                     // 插件类：只认 plugins/ 目录
                            } catch (ClassNotFoundException e) {
                                c = getParent().loadClass(name);         // 契约类：回落宿主
                            }
                        }
                    }
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
        }

        /**
         * 从模型决策 JSON 里提取 arguments（缺失/类型不对一律按空参处理）。
         */
        @SuppressWarnings("unchecked")
        private static Map<String, Object> extractArgs(Object decision) {
            Object args = ((Map<?, ?>) decision).get("arguments");
            return args instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        }

        private static void closeQuietly(URLClassLoader cl) {
            try {
                cl.close();
            } catch (IOException ignored) {
            }
        }

        private static final String SYSTEM_PROMPT_PREFIX = """
                你是一个可以调用工具的智能体。可用工具清单（由注册表自动生成，工具由插件提供）：
                """;

        @Override
        public void reset() {
            installed.forEach((id, loaded) -> {
                loaded.disposers().forEach(Runnable::run);
                loaded.plugin().onStop();
                closeQuietly(loaded.classLoader());
            });
            installed.clear();
            registry.clear();
        }

        private Object tryParse(String raw) {
            try {
                return Json.parse(raw.replaceFirst("^```\\w*\\s*", "").replaceFirst("```\\s*$", "").trim());
            } catch (Exception e) {
                return raw;
            }
        }

        @Override
        public List<Map<String, Object>> trace() {
            return List.copyOf(lastTrace);
        }
    }

    // ------------------------------------------------------------------ 演示插件：安装后带来 2 个工具

    /**
     * 演示插件 TimePlugin —— 如果它有 main 函数的人生，这就是「插件作者」写的全部代码：
     * 实现 AgentPlugin 契约，onStart 记录起点，tools() 返回带来的工具。
     * 安装时它会被释放到 plugins/ 目录（含包路径）、经 ChildFirstClassLoader 真实从磁盘加载 —— 与宿主隔离。
     */
    static class TimePlugin implements AgentPlugin {
        private Instant startedAt;

        @Override
        public String id() {
            return "time-plugin";
        }

        @Override
        public String version() {
            return "1.0.0";
        }

        /**
         * 计时起点：onStart 被宿主调用时才确立，uptime 语义准确。
         */
        @Override
        public void onStart() {
            startedAt = Instant.now();
        }

        @Override
        public void onStop() {
            startedAt = null;
        }

        @Override
        public List<ToolDefinition> tools() {
            return List.of(new UptimeTool(startedAt), new CoinTool());
        }

        /**
         * 工具 1：插件已运行时长 —— 语义诚实：从插件 onStart 起计时，不冒充宿主进程时长。
         */
        record UptimeTool(Instant startedAt) implements ToolDefinition {
            @Override
            public String name() {
                return "uptime";
            }

            @Override
            public String description() {
                return "查询插件已安装并运行的时长（自插件 onStart 起计时）";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of();
            }

            @Override
            public String execute(Map<String, Object> args) {
                if (startedAt == null) return "插件尚未启动（onStop 已调用）";
                long sec = Duration.between(startedAt, Instant.now()).getSeconds();
                long h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
                return "插件已运行 " + h + " 小时 " + m + " 分 " + s + " 秒";
            }
        }

        /**
         * 工具 2：掷硬币 —— 带可选参数 times（1-10），演示模型的 arguments 会真实传入 execute()。
         */
        record CoinTool() implements ToolDefinition {
            private static final Random R = new Random();

            @Override
            public String name() {
                return "coin_flip";
            }

            @Override
            public String description() {
                return "掷硬币，返回每次的结果（正面/反面）";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("times", Map.of("type", "integer", "description", "掷几次，1-10，不填默认 1"));
            }

            /**
             * times 是可选参数 —— 覆写 required() 返回空表。
             */
            @Override
            public List<String> required() {
                return List.of();
            }

            @Override
            public String execute(Map<String, Object> args) {
                int times = 1;
                if (args.get("times") instanceof Number n) {
                    times = Math.max(1, Math.min(10, n.intValue()));
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < times; i++) {
                    if (i > 0) sb.append("、");
                    sb.append(R.nextBoolean() ? "正面" : "反面");
                }
                return "掷了 " + times + " 次：" + sb;
            }
        }
    }

    /**
     * 本地直接测试入口：
     * <pre>
     *   java -cp target/classes cn.xiaofuge.ai.agent.step23.PluginAgent            # 无参数：自动串演完整生命周期（七幕）
     *   java -cp target/classes cn.xiaofuge.ai.agent.step23.PluginAgent 安装插件     # 带参数：单条指令模式
     * </pre>
     * 注意：每次 java 启动是一个新 JVM，安装状态不跨进程 —— 所以完整演示必须在同一进程内连跑。
     */
    public static void main(String[] args) {
        cn.xiaofuge.ai.llm.ChatModel model = cn.xiaofuge.ai.llm.Models.openAiOrNull();
        if (model == null) model = cn.xiaofuge.ai.llm.Models.mock("step23");
        PluginAgent agent = new Impl(model);

        // 带参数：单条指令模式（旧行为）
        if (args.length > 0) {
            String input = String.join(" ", args);
            System.out.println("[输入] " + input);
            System.out.println("[输出] " + agent.chat(input));
            return;
        }

        // 无参数：完整演示七幕生命周期（同一进程内安装 → 调用 → 卸载 → 未命中）
        System.out.println("=== Step23 · 插件机制完整演示（模型：" + cn.xiaofuge.ai.llm.Models.modelName() + "）===\n");
        String[][] acts = {
                {"第一幕 · 安装插件（释放 → 读清单 → 隔离加载 → 批量注册）", "安装插件"},
                {"第二幕 · 查看工具清单（模型视角）", "查看工具清单"},
                {"第三幕 · 调用插件工具：掷硬币", "掷一次硬币"},
                {"第四幕 · 调用插件工具：运行时长", "运行多久了"},
                {"第五幕 · 卸载插件（批量注销 → onStop → close）", "卸载插件"},
                {"第六幕 · 再看工具清单（插件工具已消失）", "再看看工具清单"},
                {"第七幕 · 卸载后再调（Mock：未命中守卫 ／ 真模型：可能幻觉作答）", "再掷一次硬币"},
        };
        for (String[] act : acts) {
            System.out.println("──── " + act[0] + " ────");
            System.out.println("[输入] " + act[1]);
            System.out.println("[输出] " + agent.chat(act[1]));
            System.out.println("[轨迹]");
            for (Map<String, Object> event : agent.trace()) {
                System.out.println("  · " + event.get("label") + " —— " + event.get("detail"));
            }
            System.out.println();
        }
    }
}
