/**
 * B 站配套视频（合集：古法编程，学习 AI Agent 开发 · UP主：小傅哥の码场）
 * 场景映射：home / step01 -> 第1节（整体介绍和工程搭建），stepNN -> 第 NN 节
 */
const BILI_EPISODES = [
  { num: 1, title: '整体介绍和工程搭建', bvid: 'BV1CNHL66Ekk', aid: '117500792540472', cid: '43040047559' },
  { num: 2, title: '提示词工程', bvid: 'BV1efHF6EENo', aid: '117509785128390', cid: '43083696152' },
  { num: 3, title: 'ReAct 循环，智能体的灵魂', bvid: 'BV1BWxG6vEyW', aid: '117515439050194', cid: '43110566039' },
  { num: 4, title: '工具调用 function call（ReAct）', bvid: 'BV1dHso6DEPQ', aid: '117521277521233', cid: '43137305847' },
  { num: 5, title: '上下文记忆', bvid: 'BV1DMxN6YEKn', aid: '117526914796143', cid: '43164502525' },
  { num: 6, title: '意图路由（+Jev），分类决策', bvid: 'BV1cPx461EtX', aid: '117541091413070', cid: '43238821818' },
  { num: 7, title: 'RAG 知识库，检索增强', bvid: 'BV1y14A6pEiU', aid: '117547466753762', cid: '43271064569' },
  { num: 8, title: 'llm-wiki 知识图谱（3d图展示）', bvid: 'BV1n1xm6MEbv', aid: '117555167562513', cid: '43306388110' },
  { num: 9, title: 'MCP 协议（模型上下文是怎么通过 MCP 与服务交互的）', bvid: 'BV1ABxf6kEZz', aid: '117560838261889', cid: '43336927164' },
  { num: 10, title: 'Skills 技能（扒开 Codex、Workbuddy 传输日志，分析 Skills 技能）', bvid: 'BV1iq4e6FEex', aid: '117566525738372', cid: '43364844169' },
  { num: 11, title: 'ToolRegistry 注册表（邪修，拿网关日志，分析 Workbuddy、Codex 谁牛逼）', bvid: 'BV18BW86wECe', aid: '117586977095778', cid: '43467870082' },
  { num: 12, title: '多智能体协作「规划-研究-写作-审查流水线」', bvid: 'BV1bSWV6SEQe', aid: '117594862454430', cid: '43500637845' },
  { num: 13, title: '子代理，主代理动态工具派遣', bvid: 'BV1tLWS6UEVh', aid: '117600449203391', cid: '43528226029' },
  { num: 14, title: 'A2A 协议，Agent Card 名片发现 + task_id 信封，跨代理标准化协作（常用于数字人开发）', bvid: 'BV1KhWY6eEAZ', aid: '117606220565213', cid: '43555884106' },
  { num: 15, title: 'Agent Loop 运行时：模型聪明，运行时可靠', bvid: 'BV1tXsM6KEgn', aid: '117628769142303', cid: '43667753484' },
  { num: 16, title: 'WorkflowAgent 工作流状态机，另外一种图结构思想的智能体', bvid: 'BV1SGsy6uE9H', aid: '117634490172158', cid: '43695998384' },
  { num: 17, title: 'ReAct 运行时，上下文裁剪（对照 Claude Code、Codex 官网）+ turn/step 循环', bvid: 'BV1gvss6XEXE', aid: '117639993165179', cid: '43724507821' },
  { num: 18, title: '全流程智能体，把 17 块积木拼成一台机器；守卫 → 记忆 → ReAct 循环 → 工具 → 保险丝！', bvid: 'BV1zEsi6AEK1', aid: '117646116784131', cid: '43752884592' },
  { num: 19, title: '人工介入：ask_user_question，把人变成可等待的工具！', bvid: 'BV1mhydzvEU3', aid: '117668564830466', cid: '43871178251' },
  { num: 20, title: '审批门禁：高危操作先过人。模型可以决定「做什么」，但「能不能做」要过权限矩阵', bvid: 'BV1Gb1FzpEfD', aid: '117672205354784', cid: '43891688553' },
  { num: 21, title: '沙箱设计，ClaudeCode 同类思想', bvid: 'BV1Njy1zNE2p', aid: '117679654439391', cid: '43925832353' },
  { num: 22, title: '事件溯源，根据写入日志做回放投影（Workbuddy 为啥越用越大）', bvid: 'BV1HX1pzNEBt', aid: '117685425800690', cid: '43953687498' },
  { num: 23, title: '插件机制：让能力即插即拔', bvid: 'BV13G1dzrETb', aid: '117705860449317', cid: '44055005945' },
  { num: 24, title: 'Hooks 钩子：挂上去就生效的能力拦截点', bvid: 'BV18K16z8EoC', aid: '117713695408423', cid: '44082859133' },
  { num: 25, title: 'CLI 智能体：把骨架装进终端', bvid: 'BV191kvz2E5c', aid: '117716866304542', cid: '44109988845' },
  { num: 26, title: '定时工具，给智能体装上时间维度', bvid: 'BV1LykvzEEPv', aid: '117716883145725', cid: '44110121028' },
];

/** 根据场景 id 取对应视频；找不到返回 null（step09-real 复用第 9 节 MCP 视频） */
function getStepVideo(id) {
  if (id === "home" || /^step1$/.test(id)) return BILI_EPISODES[0];
  if (id === "step09-real") return BILI_EPISODES.find(function (e) { return e.num === 9; });
  var m = /^step(\d+)$/.exec(id);
  if (!m) return null;
  var n = parseInt(m[1], 10);
  return BILI_EPISODES.find(function (e) { return e.num === n; }) || null;
}

/** 生成右侧文章的视频嵌入卡片（点击封面再加载 iframe，避免不必要的播放器请求） */
function renderVideoEmbed(id) {
  var v = getStepVideo(id);
  if (!v) return "";
  var src = "//player.bilibili.com/player.html?isOutside=true&aid=" + v.aid
        + "&bvid=" + v.bvid + "&cid=" + v.cid + "&p=1&autoplay=0";
  var page = "https://www.bilibili.com/video/" + v.bvid;
  return '<div class="video-embed" data-src="' + src + '">'
    + '<div class="video-embed-head">'
    + '<span class="video-embed-tag">📺 配套视频</span>'
    + '<span class="video-embed-title">第' + v.num + '节 · ' + v.title + '</span>'
    + '<a class="video-embed-link" href="' + page + '" target="_blank" rel="noopener">B 站打开 ↗</a>'
    + '</div>'
    + '<div class="video-frame"><button class="video-embed-poster" type="button" aria-label="播放视频">'
    + '<span class="video-embed-play">▶</span>'
    + '<span class="video-embed-hint">点击加载 B 站播放器</span>'
    + '</button></div>'
    + '</div>';
}

/** 事件委托：点击封面时注入真正的 iframe（全局绑定一次） */
(function () {
  document.addEventListener("click", function (ev) {
    var btn = ev.target.closest(".video-embed-poster");
    if (!btn) return;
    var card = btn.closest(".video-embed");
    var frame = card && card.querySelector(".video-frame");
    if (!frame || frame.querySelector("iframe")) return;
    var iframe = document.createElement("iframe");
    iframe.src = card.dataset.src;
    iframe.scrolling = "no";
    iframe.setAttribute("frameborder", "no");
    iframe.setAttribute("framespacing", "0");
    iframe.setAttribute("allowfullscreen", "true");
    frame.innerHTML = "";
    frame.appendChild(iframe);
  });
})();
