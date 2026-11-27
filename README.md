# 哔哩NP

把 [BiliRoaming](https://github.com/yujincheng08/BiliRoaming)（功能基准：[BiliRoamingX](https://github.com/BiliRoamingX/BiliRoamingX)）、空降助手（[BiliSponsorSkip](https://github.com/makabaka11/BiliSponsorSkip)）、bili-hook、bili-part-fix 四个模块整合为**单一 LSPosed 模块**，适配哔哩哔哩 Android 客户端 **7.4.0（7040300）**，基于 **libxposed Modern API 102**，代码全部独立重写（MIT）。


## 功能与诚实状态

| 功能 | 状态 | 说明 |
| --- | --- | --- |
| 空降助手（跳过恰饭片段） | ✅ 全链路 + 宿主内 UI | `PlayURLMoss.playView` 身份钩（签名级核验）+ bsbsb.top 官方契约（origin/x-ext-version 头已补）+ 片段解析收敛（上限 64 条/1h/±2s 过期判定）+ 三态决策 + seek；宿主内「账号与统计」页：私有 ID（掩码/生成/导入/清空）、公开用户名、公开 ID 派生（SHA256 迭代 5000 次 → 64 位）、本地统计（总量 + **按分类分列**）、贡献数据展示；**封面分类角标覆盖 首页推荐 / 热门 / 关注 / 用户空间页 / 搜索页**（搜索页走 `SearchMoss` 数据面 + 标题反查，2026-11-04，见 `docs/阶段记录-2026-11-04-搜索页封面标记.md`），分类色沿用上游色表；**滑动中不建角标、停下 150ms 补齐**（首页快速滑动 janky 32%→8~16%，2026-11-04，见 `docs/阶段记录-2026-11-04-搜索页封面标记.md` §7.4）；联网与提交默认**关** |
| 画质解锁 | ✅ 引擎+钩层 | 决策门（登录 ∧ 所选档为会员档）；VIP 谓词**窗口化伪造**（帧外真实值）——比上游 7.4.0 的全局伪造更严；请求侧改写 qn/fourk，响应路径不碰 |
| 去广告 | ✅ 12 site | 开屏/相关推荐/播放器上方广告位折叠/首页推荐流（JSON+brpc 双过滤）/搜索 CM |
| 兼容修复 | ✅ 引擎（钩层部分待定） | Smart Auto 解码策略纯引擎（27 测）；运行期 selector 钩待 7.4.0 符号核对 |
| 哔哩漫游 lite | ✅ 批次8 主体 + AB 配置面 | **A 区**：番剧/UGC 下载权限放行、小窗、首页 tab 注入（添加其它地区番剧/韩综/影视）、试看大会员清晰度、复制 access_key、下载权限判定入口；**D 区**：推荐封面比例、自定义底栏（入口名沿用上游「需要展示的底栏项目」）、自定义主题色、隐藏功能总闸（6 项 AND 联动）；**B 区**：跳过视频激励广告；**AB 配置面**（`blconfig` 的 `Contract#get` 覆盖 + 布尔定型层，装载点在 `Module.onHostReady` 的 DexKit 之前）：禁用AVIF图像格式（+本版本真键 `ff_image_avif_disable`）、禁止采集隐私信息（上游 10 键 + 本版本真键 `ff_open_collect_app_list`）、禁止直播及视频P2P上传（3 键）、优选稳定CDN 的 AB 半条（`ijkplayer.p2p_download`）、强制旧版收藏逻辑、添加频道中心、禁用打开非官方网页警告（**后三项在 7.4.0 无读取点，见「已知边界」**）；其余为 E 区 8 项与 F 区维护工具 |
| 维护工具 | ✅ 批次6 | 配置备份/还原（导出 JSON、导入还原、恢复默认）、清除 hook 缓存（强制下次冷启动重扫锚点）、启动运行信息提示 —— 全在模块菜单的「维护」分组，零宿主锚点依赖 |

> 覆盖面对照《哔哩漫游-完整功能清单.md》（113 项）：**✅ 123 / ⚠️ 半装 27 / 协议级 MISSED 7 / CDN 边缘待拍板 4 / 如实不做 12 / 不移植（作者渠道类）10**。半装项各自为何只到半装，逐条写在清单行内，不糊；批次13 起把「上游属性名不带前缀 → 全仓 grep 零命中」这一类误判（评审第四轮 §7.3）逐条推翻，批次14 再补首页 JSON 面六项（热门四件 / 禁止自动刷新 / 屏蔽个性化推荐指引），批次15 补弹幕与播放器 protobuf 面六项（时间点空降 / 恢复旧版弹幕设置面板 / 自动选择AI中文字幕 / 记住无损 / 全局关闭章节进度条 / 小窗禁自动连播），批次16 补视频详情页十一项（关注引导 / 活动标签 / 仅UP主投稿视频 / 移除所有内容 / 竖屏模式视频过滤落地；不锁定旋转、外部下载器、报告评论审查待做；移除充电专属、竖屏页面样式、禁止自动订阅合集三项 7.4.0 dex 0 hit 如实不做），批次17 补用户空间页（「允许查看拉黑你的UP主空间」落地为 site 105 的 okhttp JSON 改写；「自定义访问密钥」改为可点行并复用既有 `roam.access_key`；「反馈」「TG更新频道」归入不移植作者渠道类，行内如实标注不再占位），批次18 补清晰度与数量展示（清晰度三项改为 `cycleRow`：半屏「跟随全屏 / 指定档」、Wi-Fi 与移动网络全屏各自取档，落点是既有 site 9 的 `setQn` **抬升式**改写 + `ConnectivityManager` 网络判定；「数量精确展示」钩宿主 `com.bilibili.base.util.NumberFormat` 的计数方法直返数字，比上游只改两个页面的 TextView 覆盖面更宽），批次19 补旋转与听视频（「不锁定屏幕旋转方向」在 `PlayURLMoss#playView` 响应侧读 dash 宽高、由 `VideoDetailsActivity#onResume` 的 `WeakReference` 追踪当前页后写 `setRequestedOrientation`；「添加听视频」在 `AccountMine` 的「更多服务」`itemList` 头部插 `bilibili://podcast`），批次21 补「默认原画」（直播取流 URL 重签 `qn=10000`，签名走**宿主自己的** `com.bilibili.nativelibrary.LibBili#signQuery` —— 上游 `Utils.signQuery` 本来就是 patcher 从宿主抄过去的空桩，所以本模块不携带 appkey/appsec；响应侧按 `accept_qn` 条数 / qn 差值 / `hevc` 末位把 `format.codec` 收敛到 1 条），批次20 补「报告评论审查结果」（观察 okhttp `POST /x/v2/reply/add` 取 `rpid`，0.5s 后 `ReplyMoss#replyInfo` 快查、8s/带图 15s 复查，异常时按 `BusinessException` 码 -404 / 12006 区分「有效 / 折叠 / 删除」并 Toast 报告），批次22 补「修复UP主空间」（空间接口 `code!=0` 时用公开账号卡 `account.bilibili.com/api/member/getCardByMid?mid=` 取 `card`，重建一份最小可用空间 JSON 顶上 —— 该卡片接口**不需要签名**，所以这项不依赖 `AppSigner`），批次23 补「长按播放速度」（上游是编译期注入 `longPressSpeed(speed)`，本模块改**运行期两段式**：先钩 4 个手势 handler 的 `onLongPress` 打一个 400ms 的时间戳，再在改速入口 `tv.danmaku.biliplayerimpl.core.r0#b(F)` 把宿主长按默认档 2.0x/3.0x 换成用户设定值；同批的「自定义播放速度列表」经 `()[F` 全量探针确认 7.4.0 无数组锚点，维持 todo），批次24 补「调整显示大小」（上游 `DpiPatch#onCronSetDisplayDensity` 是编译期注入、7.4.0 无宿主密度入口，改钩**框架** `android.content.res.Resources#getDisplayMetrics`，按比例缩放 `density`/`scaledDensity`/`densityDpi`，并用 WeakHashMap 记原始三元组做幂等与还原），批次25 补「自动领取卡券及经验」（这一项**没有宿主锚点**：上游就是 `ApplicationDelegate` 启动 2s 后发四个 `api.bilibili.com` 请求，本模块照同样时序自建调用链；身份拿不到宿主 Cookie，改走既有的 `roam.access_key`，分享经验那条用批次21 的 `AppSigner` 签名，无密钥时整项跳过），批次26 补「翻译服务提供商」（钩 okhttp 上 `zh_converter=en2cn` 的字幕响应，把 `body[].content` 按 20 行一批送 `translate.googleapis.com/translate_a/single`（免密钥）译中文写回；上游同文件的 `t2cn`/`s2cn`/`import`/`ass→bcc` 四条分支本模块不搬），批次27 补「本地保存泰区视频播放进度」（钩 `POST /x/v2/history/report`，宿主上报成功时把 `sid`/`epid`/`progress` 合并进 `roam.th.history.<sid>`；该项**不发任何网络请求**，上游 `saveVideoHistory` 本来就只写 `vhPrefs`，本模块把记录键放进 `roam.` 命名空间，于是随配置备份一起导出/还原），批次28 补「禁止自动订阅合集」（上游是编译期注入 `shouldAutoSubscribe`，本模块改拦收藏请求：`POST /x/v2/fav/video/add` 的请求体里 `subscribe` 置 0；为此在 `OkHttpJsonRewrite` 加了第四条通道 `armRequestBody`，用 `RequestBody.create` + `newBuilder().method(...)` 重建请求），批次29 补「外部视频下载器」（钩菜单点击分发 `MenuFuncSegment#r1(String)`，命中缓存/下载项时按用户配置的包名拉起外部下载器；播放地址由 `PlayURLMoss#playView` 的 `dashVideo.baseUrl` 缓存，TTL 15 分钟；未设包名/拿不到地址/拉起失败一律退回宿主下载），批次30 补「重定义双指缩放手势」（上游是 patcher 注入 `onScale/onScaleBegin/onScaleEnd`，7.4.0 改钩手势唯一入口 `GestureService$e` 的三个方法，并用弱引用从 `<player>#T0()` 捕获播放器实例，过阈值时写 `setAspectRatio` 切「铺满/适应内容」），批次31 补「导入及保存字幕」（上游是「字幕面板加导入/保存按钮 + `zh_converter=import` 供料」，7.4.0 改成**目录式**：`.bcc/.json/.srt` 放 `…/files/bilipnp/subtitles/` → 菜单扫目录导入 → `DMMoss#dmView` 里追加「漫游导入N」轨 → 宿主按 `subtitleUrl` 来取时由本模块直接供料；另可把我们观察到的字幕体落盘）；批次33 回应用户 m03237 三条质疑（都是「菜单形状抄错」而非做不了）：① 上游首行是 `PreferenceCategory` 分组标题，本模块曾渲染成一条「首页」行 ⇒ 页内不再出现同名行，摘要挂到页面自身；② 补上上游 `showing_bottom_items`「需要展示的底栏项目」（白名单多选，勾选=展示、空/全选=全展示），与既有的「自定义底栏」（黑名单）共用同一份配置、互不打架（**2026-10-19 已去重：底栏只留这一行入口**，见批次34）；③ 「需要隐藏的顶部标签」由自由文本改为上游那套**固定 7 项多选**（直播/推荐/热门/番剧/影视/韩综/其它），新增 `roam.hide_top_tabs` + `HomeTabPolicy`，消费侧首次真正按 `tab.uri` 分类过滤**顶部标签**（旧键 `adblock.home.tabs` 改标题为「隐藏首页底栏标签（按 tabId）」，它管的是底栏）；顺带修掉 `MenuKit.alignToUpstream` 把运行时小字与实测证据文案一起覆盖掉的缺陷（`isPersistent == false` 的行不再参与对齐）。批次35（2026-10-19）过滤推荐内容按哔哩X的菜单收进子页：① 首页那 13 行平铺 + 「过滤推荐内容」总开关**全部删除**，只留一条导航行（ilter_home_recommend，无开关）→ 二级页 = 按类型过滤 / 按关键词过滤；三级页 = 关键词页（16 行，顺序同上游 FilterHomeRcmdByKeywordFragment），首页行数 34 → 20；② 新增**按类型过滤**（16 项多选，勾选=隐藏、默认全不勾；HomeRecommendTypePolicy 逐字照抄上游 rrays.xml 与 PegasusPatch.filterTypesMap，存储 oam.home.types，判定复用 HomeCardFilter）；③ 真机发现 JSON 面 BaseTMApiParser#(JSONArray)->List 在本机一次不命中（无 home_filter first call），故补 **brpc 面 site133**（BrpcRespConverterKt#a(List) 出口反射取 model 字段 → 同一引擎），home_filter brpc armed=true；配置为空时零动作。详见 docs/阶段记录/阶段记录-2026-10-19.md §3d。批次34（2026-10-19）首页底栏与顶部标签：① 「需要隐藏的底栏项目」点不开的根因是候选只有「运行期捕获」一条来源，现按「运行期捕获 → 宿主 tab 缓存 iles/home_tab_v2.data（该文件是 BaseResponse 信封 + @JSONField(name=""data"")，不是 	abData；只取 data.bottom）→ 空提示」三级取候选（parseCandidates 纯函数 + 6 组单测，启动后台预热）；② 底栏/顶部标签**语义统一为「勾选 = 隐藏」**（用户定案），默认都不勾 = 全部显示；删掉三条重复入口（「自定义底栏（本模块额外项）」「隐藏首页底栏标签（按 tabId）」「底栏三处开关的关系」），首页 37 → 34 行，旧键 dblock.home.tabs 在保存时一次性迁移；③ **过滤打到根因上**：真机探针证明 tab 数据在 Application.onCreate 之前约 3 秒就装配完（ContentProvider 早启动），原先挂在 onHostReady 的钩子必然零命中 —— 现改为在 Module.onPackageLoaded **早装** #k + fastjson parseObject 出口过滤（上游用锚点 	oJSON error 定位该类，本模块同款），配置与签名闸门延迟到钩子触发时判；真机 ottom total=5 hidden=3 kept=2、底栏由 首页/关注/会员购/我的 变为 首页/我的，顶部标签 	op_tabs removed=4 hidden=5 rest=2；④ 新增**定点复位文件通道** ilipnp/bilipnp-reset.txt（每行一个键名，只能删键、执行后自删），用于无 UI 场景复位单项配置。详见 docs/阶段记录/阶段记录-2026-10-19.md。批次32 收口：剩余 12 项（4 项结构类 Manifest/资源表、7 项锚点 0 hit、1 项语义不可确认）在菜单里全部由 `MenuKit.todo` 换成 `PrefKit.infoRow` 只读说明行，小字写明实测证据，`MenuKit.todo(` 调用点归零，详见 `docs/阶段记录/阶段记录-2026-10-17.md`。另有一次**全量覆盖审计**（对照哔哩漫游X 204 键 / 老哔哩漫游 113 键，脚本与判定表见 `docs/阶段记录/阶段记录-2026-10-17.md`「覆盖审计」节）：漫游X 命中 142（另有 59 条上游取不到标题）、老漫游 110，**真缺口 7 项**（`trial_vip_quality` 无限试用会员画质、`filter_apply_to_video` 动态过滤作用于视频分区、`disable_auto_select` 禁止自动转到动态、`auto_generate_subtitle` 生成简中字幕、`live_quality` 直播清晰度枚举、`add_custom_button` 我的页自定义按钮、`save_log` 日志导出），逐条写明了未做原因。**12 项「如实不做」已逐条给出证据台账，且菜单里全部改写成只读说明行（不再有可点的「还没实现」占位）**（分类口径见同一文档「剩余项证据台账」节；批次21 的「默认原画」、批次22 的「修复UP主空间」、批次23 的「长按播放速度」已从「需签名」「编译期注入」两类里移出并落地）—— 没有一项是「花时间就能做」的漏项。半装 27 项含：批次33 的「需要隐藏的顶部标签」（7 项与判据都照上游，但入口是模块菜单里的多选对话框、不是上游的宿主设置子页；只过滤首页首屏 top 列表，抽屉/我的页标签不涉及）、批次31 的「导入及保存字幕」（不注入宿主字幕面板按钮、不转 `.ass`、不搬 t2cn/s2cn 词典；SRT 转换只做最小可用 bcc）、批次30 的「重定义双指缩放手势」（手势类只有 `GestureService`、拿不到播放器实例，靠 `<player>#T0()` 弱捕获，捕获不到就什么都不做；上游的手势提示 toast 与震动不搬；阈值加死区 1.15/0.87 防抖）、批次29 的「外部视频下载器」（只拦菜单里的缓存/下载项，离线缓存列表等入口不接管）、批次28 的「禁止自动订阅合集」（只拦视频收藏这一条请求，合集页/追番等入口不拦）、批次27 的「本地保存泰区视频播放进度」（只做记录：上游回填侧在 `BangumiPlayUrlHook` 的 `PlayViewUnite` 钩里，7.4.0 无 `viewunite` 整族 ⇒ 不回填；也不做 `maybeThailand` 的泰区判定，非泰区进度云端本来就有）、批次26 的「翻译服务提供商」（只做谷歌免密钥端点、只处理 JSON(bcc) 字幕体；行数对不上或网络失败时整条保留原文，不搬微软端点与 ass→bcc 转换）、批次25 的「自动领取卡券及经验」（拿不到宿主 Cookie 存储，改用 `roam.access_key` 做身份；未抓过密钥时不发请求；分享经验要求返回 `data.toast` 才算成功）、批次24 的「调整显示大小」（钩框架 `getDisplayMetrics`，宿主所有 dp/sp→px 都会跟着变，等于全局缩放；没有做单页豁免，也没搬上游的「重启后调 cron 再设一次」）、批次23 的「长按播放速度」（只接管宿主自带的 2.0x/3.0x 两个长按档，未搬上游的「自定义速度数组」；手势标记靠 400ms TTL 判定，超时即放行）、批次22 的「修复UP主空间」（重建 JSON 的字段集与上游一致，但 `archive/season/…` 等板块只给 `count=0` 的空列表，不搬上游的动态流与投稿列表；卡片接口取不到时原样放行宿主响应）、批次21 的「默认原画」（只抬 qn 与收敛 codec，未做上游同文件的「优选 gotcha CDN」；签名失败时该项自动放行原请求，不报错）、批次14 的「禁止自动刷新」（JSON 解析路径 `BaseTMApiParser#d` 已覆盖，brpc 路径的 `PegasusFeedResponse.config` 未单独打点）、批次15 的「记住无损设置开关状态」（7.4.0 没有可读的上次选择，值钉为开启）、批次16 的「竖屏模式视频过滤」（只搬按 `goto` 类型过滤一段，播放量/时长/UP/uid/关键词联动未搬）、批次18 的清晰度三项（7.4.0 的 `PlayViewReq` 没有任何屏幕状态字段 ⇒ 请求层分不出半屏/全屏，本模块只在 `setQn` 上做**抬升**：不覆盖用户手选更高档、不伪造 `fnval/fourk`；宿主也没有 Wi-Fi 侧默认清晰度键，网络判定由本模块自带）与「数量精确展示」（钩 `NumberFormat` 的计数方法面比上游宽，但格式化时长/播放时长类方法未覆盖）、批次19 的「不锁定屏幕旋转方向」（没有上游的 HD 版前置判定 `Utils.isHd()`，7.4.0 里也没有可读的「当前是否 HD 版」标志 ⇒ 对所有详情页播放都按 dash 宽高改方向）、批次20 的「报告评论审查结果」（不搬上游的模块关键词自律提醒；结果改用 Toast 而不是 AlertDialog；`oid` 取不到时只判「有效 / 无效」，不细分折叠与删除）。

每个钩子点的真实状态（ARMED / MISSED + 原因）都写入 `HookRegistry` 并在启动时输出到日志 —— 不用聚合计数糊弄人。

## 目录结构

| 路径 | 内容 |
| --- | --- |
| `app/` | 模块源码（Kotlin + resources + 单测）；构建产物在 `app/build/`，不纳入版本管理 |
| `docs/` | 全部过程文档，按类型分五个子目录（见 `docs/目录说明.md`） |
| `_upstream/` | 上游 BiliRoamingX 源码（`brx_src/`）与 47 个设置页 XML（`settings-xml/`）——**菜单行序的对照基准**，见 `_upstream/README.md` |
| `_scratch/` | 取证脚本与数据表（`dxq.py` / `mproto.py` / `mname.py` / `implof.py` / `replace_todo.py` 等）；历史日志与截图已移到 `F:\文档\Deepseek Harness EAC\_归档\2026-10-17-哔哩NP整理\` |
| `tools/` | 真机验证、锚点审计、单测镜像、签名安装、上游拉取脚本 |
| `图标/` | 应用图标源图与各密度导出包（`android-icons.zip`） |
| 根级 md | `README.md`（本文件）、`技术方案.md`、`哔哩漫游-完整功能清单.md`、`菜单-全清单（按顺序）.md` |

## 构建

```
JDK 21 + Android SDK（platform 35）
gradlew assembleDebug --offline     # 或 assembleRelease（需在 local.properties 配 bilipnp.* 签名）
gradlew testDebugUnitTest           # ⚠️ 需经 tools/Run-Tests.ps1（非 ASCII 路径约束，见下）
```

- 单测必须经 `tools\Run-Tests.ps1`：Gradle 测试 worker 无法从含非 ASCII 字符的类路径加载类（对照实验已复现），脚本会把工程镜像到 `D:\bilinp_proj` 再跑。
- `tools\Audit-Anchors.ps1`：移植任何新钩子前，先对照 7.4.0 dex 描述符表做锚点审计（缺失锚点必须重定位或进"不做"清单，禁止猜名）。

## 安装与验证

1. LSPosed 中安装本模块，作用域 `tv.danmaku.bili`，激活后强停哔哩哔哩重开。
2. 模块设置入口：**「我的」页 → 更多服务 → 哔哩NP**（日常入口），或 LSPosed 模块页「打开设置」。
   （★ 2026-10-21 用户定案：宿主「设置」页里那条原生入口已移除，宿主设置页保持原样。）
3. 诊断：
   - logcat 过滤 `BiliNP`；
   - `/sdcard/Android/data/tv.danmaku.bili/files/bilipnp/bilipnp.log`（双通道日志，敏感字段自动脱敏）。
4. 安全闸门：宿主签名指纹不符（重打包体）时**拒绝装载**全部业务钩子
   （官方 7.4.0 证书 SHA-256 `93ba270f…faf5910e` 已内置）。
5. 维护（在模块菜单里点「维护」分组）：
   - **导出配置（备份）**：把**已修改过**的配置项写成 `/sdcard/Android/data/tv.danmaku.bili/files/bilipnp/bilipnp-config.json`（只导出已改项 —— 默认值是代码常量，导出全表会在升级后把新默认值回退成旧值）。
   - **导入配置（还原）**：把 JSON 放到同目录并命名为 `bilipnp-config.import.json`，点该行即还原（逐键过白名单/类型/值域，非法键跳过而不中断；**重启哔哩哔哩后生效**）。
   - **恢复默认配置**：删除全部已写入的配置键，回落代码默认值（同样重启后生效）。
   - **清除 hook 缓存**：删除 `codeCacheDir/libdexkit-<abi>.so`、复位进程内 `HookRegistry` 登记表、并置位「强制重扫」标志 —— 下次宿主冷启动会在装钩前清空登记表重来。**本模块没有持久化锚点缓存**，所以这一步的实际作用是「强制重扫」，不是「省掉一次解析」。
   - **启动时提示运行信息**：宿主冷启动时用 Toast 报出宿主版本与当前启用中的功能（默认关闭）。

## 已知边界（诚实声明）

- 以下验证均需**真机**：LSPosed 激活、DexKit 运行期解析、
  实际跳片段/过滤实效、推送通道 recv/push 配对、入口注入、签名闸门拒绝实测。
  （2026-10-16 已接上设备并完成 AB 配置面的真机复验：装机早装 / watcher 解析实现类 / 覆盖生效 / 开关全关零差异，
  证据在 `docs/真机验证/真机验证-20261016-AB配置面.log` 与 `docs/评审/评审-AB配置面-2026-10-16.md` §5；其余各项仍未逐项复验。）
- **AB 配置面的「对齐」与「本版本有效」是两件事**：上游 `abHooks` 那 15 个键里有 3 族在 7.4.0 的 18 个 dex 里
  连字面量都没有（`ff.image.avif_degrade`/`ff_noavif_enable`、10 个 `ff_open_*`、`ff_player_fav_new`/
  `ff_channel_redirect_to_search`/`ff.webview.controller.switch_tips_whitelist`）⇒ 覆盖表保留（对齐 + 等宿主升级），
  但本版本不生效；本版本真在用的两个键是补上的 `ff_image_avif_disable` 与 `ff_open_collect_app_list`
  （证据链见 `docs/评审/评审-AB配置面-2026-10-16.md` §2.4）。受此影响，菜单里的「强制旧版收藏逻辑」「添加频道中心」
  「禁用打开非官方网页警告」三项在 7.4.0 上不会生效。
- 空降助手 `playView` 的哪个重载真正被调用、seek 方法签名，依赖运行期确认。
- compat 的运行期锚点（`MediaItemParams` 等）在 7.4.0 已更名，需符号核对后再装。
- 「清除 hook 缓存」的 DexKit 查询缓存部分为**前瞻接线**：当前 `DexWarmUp` 用的是
  `DexKitBridge.create(path)`（无 cache bridge），`DexKitCacheBridge.clearAllCache()`
  已在 `HookCache.clear()` 里 runCatching 调用，将来接上 cache bridge 即自动生效；
  未接时该调用无副作用。该 API 带 `@Experimental` 标记，编译期有两条 warning（预期）。
- 配置备份格式**只含四类标量**（Boolean/String/Int/Long，与 `Prefs.write` 严格一致）；
  上游用 StringSet 存多值的键在本模块一律是换行分隔字符串，故备份里不含数组。
  导入时遇数组键**跳过并计数**，不猜分隔符。

## 许可

- 本模块：MIT
- 依赖：dexkit（Apache-2.0）、androidx/material（Apache-2.0）、org.json（JSON license）
- BiliRoamingX / BilibiliSponsorBlock / bili-hook / bili-part-fix 仅作为**功能语义与锚点定位**参考，未复制其源码（GPL-3.0 传染规避，见技术方案 §5.4.4 / R10/R20）。
