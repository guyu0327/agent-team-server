# 智群 AgentTeam · 服务端

简体中文 | [English](README_EN.md)

AI 智能体团队系统的后端。基于 [AgentScope Java] 的 ReAct 循环实现真正的智能体编排：@项目经理提一个需求，他会自动拆解任务、把工作委派给程序员和测试、按需创建项目群，完成后把总结发回你的单聊。

## 相关仓库

- 前端界面 [agent-team-web](https://github.com/guyu0327/agent-team-web)：Vue 3 + TypeScript + Pinia，聊天应用布局深色界面
- 桌面壳 [agent-team-desktop](https://github.com/guyu0327/agent-team-desktop)：Electron 打包分发，自动拉起本服务并管理数据目录与备份

## 核心机制

### 回复规则
- @谁谁回；没人被 @ 时全员依次回复（后一个能看到前一个的发言）
- 回复字数范围（`agents.reply_min_chars` / `reply_max_chars`，V25 迁移，默认 0–120，上限 ≤0 不注入限制）：提示词软引导「简明扼要、说清即止」，非硬截断；开启的智能体（单聊/群聊直答与编排者轮）正文按独立行 `---` 分隔符流式切分成多条消息（`splitSegmentOnMarker`：分隔符跨增量拼接也能命中，末尾未触发的分隔符收尾时剥离，前段无内容时吃掉分隔符并带 `replay` 全量回填纠正），被 `delegate` 成员只注入字数引导、不带分隔符教学（单占位消息回合切不动，避免原样漏进正文）
- 插话（回复进行中发送）：开轮以句柄表 `putIfAbsent` 原子占位，桌面发送/多窗口/定时任务/通道触发统一走这一道——回合进行中收到的新消息不再排队或拒绝，而是立即落库并扇出给观察者（气泡即时可见），发送请求只回执 `user_message` + `done`（带 `interjected=true`）即刻结束；当前成员说完手头这条回复后剩余原计划作废，以插话为新触发开子回合（单聊同一智能体接着回，被动群聊按插话内容重新确定应答者，自由讨论由编排器重新选人），子回合内可继续被插话；插话置位与回合尾消费同持句柄锁互斥，不存在「受理了却没人消费」的窗口；定时任务开轮撞车顺延 1 分钟重触发，QQ/微信通道等空闲后重试
- 「只说不做」纠正：单聊/群聊成员/自由讨论一整轮零工具调用、纯文本收尾时，由同一对话模型对回复做一次结构化反思判定（`violated` + 一句话理由）——替代此前的行动意图正则句式匹配，「我去确认」「我会逐处修改」等承诺的表述变体都追得住、闲聊寒暄不再误伤；确认「只说不做」才追加一条不落库的纠正指令让同一智能体立即重跑一轮（仅一次防循环）；判定提前到段关闭前完成，不留「说完话又闪思考动画」的间隙；纠正只进模型上下文、不进聊天记录，命中与重试记运行日志（`type=reply`）。所有智能体（含编排者与被委派成员）的系统提示统一注入行动纪律（`ConversationStreamSupport.ACTION_DISCIPLINE`）压第一发生概率：需要执行的操作当轮立即调用工具完成，「这就去」式承诺文字与括号旁白不算做——纠错重试只做兜底，不当地常驻流程。定时任务触发轮的同款兜底见编排协作（零有效执行即纠正重试，最多三轮）
- 行动凭证（防「过去时」谎报）：注入模型的历史只含文字消息，工具调用证据从不下轮带走——模型上一轮口头说「已删除」，下一轮就当真不复核。现在每轮历史末尾由系统附加一条独立合成消息【系统行动记录】（`ConversationStreamSupport.actionRecordMsg`，user 角色 + `BYPASS_MULTIAGENT_HISTORY_MERGE` 旁路标记，不与任何发言混排）：逐轮「发言摘要 → 实际执行：tool『目标』」（近 20 轮），无执行的轮次标注「未执行任何工具」，全程零执行则写明「凡叙述已完成的地方都没有事实依据」；行动纪律同步补过去时条款——断言「已完成」前先对照行动记录，拿不准实际状态先调工具核实，并明令禁止在回复中出现该记录格式（曾把凭证以括注附在发言文本尾部，模型学会伪造「（实际执行：…）」话术、连判定器都被骗过——已回滚，凭证只由系统侧发出）。判定与纠正指令同步加固：整轮零工具调用时回复里凭证样式的文字只算自我声明、不作为已执行依据；纠正改为「先调工具核实、再真正完成、再基于结果汇报」；上下文压缩转写每条附执行标注（`execNoteOf`），压缩提示词要求区分「说过」与「做过」，摘要只把真实执行写成已完成
- 失败轮不重试：流式回复因异常（API 断流/超时等）失败时，报错即终止本轮，绝不进入纠正重试——否则失败后还会静默再跑一轮，用户看到报错动画却停不下来；轮与轮的间隙也会检查停止标记，终止请求即时生效
- 群聊回复（被动与自由讨论）统一接入 AgentScope 的 `OpenAIMultiAgentFormatter`：历史里的成员消息与用户消息都携带发言人名称，请求侧合并为带署名的 `<history>`，成员能分清「谁说了什么」，不会把其他成员的发言当成自己的历史；自由讨论的「轮到你发言」「选下一位发言人」等控制指令通过 `MessageMetadataKeys.BYPASS_MULTIAGENT_HISTORY_MERGE` 标记保持为真实用户轮，不混入历史
- 编排者是会话角色（`conversations.host_agent_id`，V24 迁移；全局 `is_orchestrator` 退役不再读写、字段保留）：单聊一律走编排路径（任何智能体都可 create_team 拉群协作）；存量群聊按原全局编排者自动预填会话编排者（多个取最早入群者，单聊不迁移）。群聊设置了编排者时——被点名或没 @ 具体人都由他单独运行协作循环，其他成员由他调度；未设置则全员依次回复；编排者被移出群/删除时自动清空回退依次回复。`PUT /api/conversations/{id}/host` 设置/更换/清除，建群请求 `hostAgentId` 直接指定，谁拉群谁默认是该群编排者
- 群聊模式（`chat_mode`）：被动（默认，按上述规则）| 自由讨论。自由讨论全员接龙（编排者角色休眠，选到也按普通成员回复，切回被动自动恢复）：由虚拟「编排器」逐轮选出下一位发言人——不落库、不进群成员名单的决策角色，模型默认用编排者的预设（缺失时回退第一个配置完整的成员，owner 与 preset 成对取同一人），决策同时给出首选与备选、按 7:3 加权随机，并参考输入末尾附的发言统计，避免同样两三个人包办整场讨论；直到编排器判定结束、达到总超时或用户终止（ReAct 迭代与接龙轮数不再设上限，时长完全由「回合限制」兜底）；编排器决策有兜底链路——结构化输出解析失败自动重试一次（强调按字段作答），首选缺失或匹配不上时备选直接顶上，模型纯文本回答按成员名兜底解析（成员名优先于结束关键词），首轮解析失败自动指定成员开场，判定结束/超时/解析失败/决策失败等收场原因均记运行日志（`type=discussion`）；提示词锚定上下文关联度（被提问、被点名、发言里明确期待回应的成员优先）并鼓励成员互相提问接话，避免讨论后期越来越沉默；`PUT /api/conversations/{id}/mode` 切换，建群时可通过 `chatMode` 直接指定
- 回复语言（跟随系统语言）：桌面端设置页切换语言（中文/English）时同步至后端（`app_settings` 的 `app.language`，`GET/PUT /api/settings/language`），三条回复链路（单聊/群聊成员直答、编排者轮、协作被委派成员）的系统提示注入回复语言指令——中文设置注入「始终使用简体中文回复（代码、命令、路径与专有名词除外）」、英文设置为英文同款；两态都显式注入（混合语言输入下回复语言的确定性更好），进行中的回合不受影响、下一轮生效；上下文压缩摘要与自由讨论选人决策不注入（摘要跟随会话内容语言，选人输出为结构化成员名）

### 编排协作（透明协作）
四个团队工具在编排路径上挂载（单聊与群聊编排者轮——单聊人人可拉群协作；被动群里未当编排者的成员 @ 回复不挂）：

| 工具 | 作用 |
| --- | --- |
| `list_team` | 查看可委派的成员及职责与能力（是否具备图像生成等） |
| `create_team` | 需要成员参与时（哪怕 1 个）先创建项目群，协作过程进群；编排者 + 成员 + 用户构成协作多方，谁拉群谁默认是该群编排者 |
| `delegate` | 委派子任务；成员用自己的人设和模型独立执行，输出作为真实消息流式展示；完整任务卡不再插入消息流，改记入运行日志（`coordination` 类型，点击展开全文），群里只看编排者的自然语言安排说明与成员输出（编排者提示词要求委派前后自然语言说明把什么任务委派给了谁、为什么）；单聊中 delegate 被禁——建群是协作唯一入口 |
| `finish` | 提交最终总结：建过项目群时先在群里完整公示（主持词后紧跟结论，不因只发单聊而在群里断尾），再发回用户发起请求的会话；直接在群里发起的协作不重复公示 |

- 协作全程透明：编排者的每段发言、成员的完整输出都是真实持久化的聊天消息
- 编排者发言按工具调用自动切分为多段气泡（开启回复字数范围的编排者另按独立行 `---` 分隔符切分长内容）
- 协作状态跨会话扇出：`create_team` 建群后的 `coordination_start` 与协作结束时的群 `coordination_end` 按项目群登记回合快照并实时扇出给群观察者——项目群的「正在协调团队」横幅实时可见，协作中切换/重进群聊也能恢复；`coordination_start` 携带 `mode`：`task`=单聊执行任务（编排者自己动手干活）、`team`=团队协作（已建群或在群里协调）——发起单聊的横幅在 `create_team` 建群那一刻从「正在执行任务」切「正在协调团队」，任务协作群直接以 `team` 开轮，重连重放按当前模式恢复
- 编排者系统提示明确：受控操作被拒绝（如终端命令未获授权）时必须在群里说明情况与调整方案，不许默默跳过
- 编排者提前感知成员能力：`list_team` 返回成员职责与能力（是否具备图像生成），系统提示也注入成员能力清单，绘图任务只会委派给具备图像生成的成员
- 回复进行中可随时终止：`POST /api/conversations/{id}/stop`（覆盖普通回复、编排协作与自由讨论，直接掐断在途模型请求并按拒绝唤醒待审批请求，已产生的输出保留——正文段照常收口落库，思考/联网/浏览/工具活动等段间残留由 `ConversationStreamSupport.persistResidue` 补落成消息，不随缓冲丢弃）
- 限制：ReAct 迭代不设上限；回合总时长、单次回复与空闲超时可在设置页配置（默认 60 / 5 / 5 分钟，持久化于 `app_settings` 的 `coordination.limits`），到时自动终止。总时长从回合进入即计时（含工具注册、智能体构建等准备段，到点由守护线程掐断在跑调用并撤下审批/提问/计划确认卡片）；空闲超时=事件间隔超限且无工具在跑即中止（模型/网关静默挂死不再白等总时长，长命令与 ask_user/审批/计划确认等待属进行中的工具调用不计空闲）；单聊、群聊、协作、外部通道全部回复回合通用

### 文件工具（沙箱）
- 所有智能体（含普通单聊直答）都运行在 ReAct 循环上，文件能力来自 AgentScope harness 的 `FilesystemTool`：`read_file` / `write_file` / `edit_file` / `grep_files` / `glob_files` / `list_files`，另有 `execute` 终端命令工具（Windows 下为 cmd）
- 沙箱 = 主工作区目录 + 白名单目录 + 会话授权目录：相对路径解析到主工作区；绝对路径必须落在允许范围内，越界请求会返回错误说明供模型自行纠正；Windows 多盘符按路径自动路由到对应文件系统
- 会话工作区（群聊）：群聊可指定专属工作区目录（建群时传 `workspace` 或 `PUT /api/conversations/{id}/workspace`，`conversations.workspace` 列）——该群的相对路径基准与沙箱首根切换为会话工作区（全局主工作区与白名单仍可按绝对路径访问），execute 的 working_directory、`view_image` 相对路径与文件卡片打开路径同口径；目录由后端校验（禁安装目录）并自动创建；群名未被手动改过（`title_custom=false`）时设置/更换工作区自动跟随目录名，AI 自动命名让位；分叉群聊继承源群工作区。工作区级配置随目录生效：根目录 `AGENTS.md` 每回合现读注入为项目协作指令（单聊/群聊成员/编排者委派同享，编排者随协作目标动态切换；未设会话工作区时读全局主工作区根目录的；超长截断保头部并记日志，与用户最新明确要求冲突以用户为准），根目录 `.agents/skills` 下的技能自动对全体成员生效且同名遮蔽全局（`scope.json` 可停用或收窄为成员白名单，见「智能体技能」）
- 会话授权：用户在聊天输入框附加文件/文件夹后，该路径自动对本会话开放读写（`conversation_file_grants` 表）；编排者建群时会把发起会话的授权复制一份到项目群（两份副本互相独立），文件工具的作用域全程跟随当前协作目标会话，群内撤销立即生效
- 通过 `PUT /api/settings/workspace` 运行时修改全局沙箱，立即生效，重启不丢（持久化于 `app_settings` 表）；主工作区与白名单目录禁止设到应用安装目录内（含同机其他副本的安装目录——重装/卸载会清空该目录），违规保存返回 400，存量违规配置在启动检查时记运行日志警告
- 文件/目录选择：桌面壳调用系统资源管理器原生对话框，前端拿到真实路径后交给后端

### 受控操作审批（人审卡片）
- 写入（`write_file`）、修改（`edit_file`）、终端命令（`execute`）、打开网页（`browser_open`）与键鼠操控（`computer`，见「本机键鼠操控」，无白名单项）是受控操作：智能体发起时回复暂停，前端弹出审批卡片，展示发起智能体、操作类型、目标文件/网址与完整内容/命令
- 四个决定：**允许一次** / **本会话允许**（持久化于 `operation_grants` 表，按会话+操作类型生效，同类操作后续不再询问，并立即放行该会话同类型的其他待审批请求）/ **拒绝** / **加入白名单**（仅打开网页：把目标域名写入全局白名单并放行本次，同会话其他命中该域名的待审批请求一并放行）；卡片 120 秒未响应按拒绝处理
- 被拒或超时的操作不会执行，模型收到拒绝说明并被告知不要反复重试；会话删除或消息重置时自动清除本会话授权；终止协作/讨论或归档会话时按拒绝唤醒全部待审批请求
- 任务触发回合的自动放行：定时任务后台触发时没有人在审批卡片前，按任务级「后台自动放行」配置直接决定——写入/修改按 `auto_write`（默认放行）、终端命令按 `auto_shell`（默认不放行）、打开网页按 `auto_browser`（默认不放行），放行类型显式穷举：键鼠操控与未知类型在后台轮一律拒绝（无人监督时不给真实屏幕操作开口子），未放行的操作立即按拒绝返回（不再空等 120 秒）；放行与拒绝均记入运行日志（「后台自动放行」/「后台未授权拒绝」）；编排者本人与被 `delegate` 成员的审批均跟随任务策略，对话里手动执行不受影响、仍走人审卡片（V10 迁移 `auto_write` / `auto_shell`，V17 迁移 `auto_browser`，任务表单可开关）
- 框架 `FilesystemTool` 没有删除工具，删除文件只能经 `execute` 命令完成，同样需要审批
- 决定接口：`POST /api/conversations/{id}/op-grant`（`requestId` + `decision: once|conversation|deny|whitelist`）
- 会话工具授权可查可撤可开：`GET /api/conversations/{id}/op-grants` 列出本会话已授权的受控操作（opType + 授权时间），`DELETE /api/conversations/{id}/op-grants/{opType}` 撤销，`PUT /api/conversations/{id}/op-grants/{opType}` 主动开启（等同审批卡「本会话允许」，落库后同类操作不再弹卡，开启记运行日志）——审批判定每次调用实时查库，开/撤即时生效；前端「会话授权」弹层分「文件」与「工具」两区展示，工具区 5 类操作一行一个开关
- 域名白名单：`app_settings` 的 `browser.automation` 随无头开关一并持久化（`PUT /api/settings/browser` 的 `whitelist` 数组）；命中（条目本身或其子域名）的 `browser_open` 在会话授权检查之后直接放行，不弹卡片也不受任务后台放行策略限制，并记「域名白名单放行」运行日志
- 智能审批（`conversations.review_enabled`，V33 迁移；「工具授权」弹层顶部开关）：开启后，会话授权与域名白名单都未命中的申请先交「审批官」裁决——独立于智能体之外的纯审批模型（不进通讯录、无记忆无工具，`SmartReviewService` 用当前会话的对话模型临时建无工具 ReActAgent + 结构化输出裁决，60 秒超时，失败/拿不准返回 null 落回人审卡片）：合理放行（不落库，每次申请都过审）、可疑拒绝（计「被拒」）、拿不准转用户；单聊/群聊编排者/被委派成员三条审批链路全覆盖；定时任务后台轮同样归审批官把关，删文件/删技能/动任务/动 MCP 等不可逆红线在后台轮仍一律拒绝不交模型；审核过程经 `tool_activity` 通道实时提示（`tool=smart_review`），结论（放行/拒绝/转用户 + 理由 + 耗时）随下一条发言消息持久化到 `messages.tool_activity`；放行/拒绝/转用户逐条记运行日志（`type=smart_review`）

### 会话归档（历史会话）
- `conversations.archived_at` 非空即视为已归档（历史会话），活跃列表与单聊复用查询一律排除，避免「恢复后又被旧会话顶掉」
- 归档入口：`POST /api/conversations/{id}/archive`（先中断进行中的回复/协作，再落归档标记；空会话直接物理删除，不产生空历史），适用于删除/解散/开始新会话等所有「聊天消失」操作
- 恢复：`POST /api/conversations/{id}/restore` 把会话拉回活跃列表；单聊冲突时，同智能体已有活跃单聊会先入历史（有消息）或被物理删除（空会话），保证同一智能体始终只有一个活跃单聊
- 归档只清置顶与未读，成员、文件授权、消息全部保留，恢复后可直接继续聊；彻底删除仍走 `DELETE /api/conversations/{id}`
- 历史列表：`GET /api/conversations?archived=true`，可选 `agentId` 过滤与其相关的会话（单聊命中或群聊含该成员）

### 上下文压缩（滚动摘要）
- 注入模型的总量有预算（token 口径，`app_settings` 的 `context.compression` 持久化，`GET/PUT /api/settings/context-compression` 读写）：生效预算常驻按 min(用户设置预算, 会话当前模型的官方上下文窗口)（目录 `ctx`）取小——用户设 200K、模型 1M 时按 200K 走，模型窗口更小（如 128K）时按窗口走、自动提前压缩防溢出，模型未收录回落用户设置预算（默认 100K，K 单位设置范围 50K-1000K）；指示条 payload、触发判定与保留段切分共用同一生效值。回合开始时按总注入量达到预算 90% 则触发压缩——总注入量优先取会话实测锚点（`conversations.last_context_tokens`，V37 迁移：每次模型调用以 provider usage 的真实 prompt_tokens 覆盖，压缩成功/图片已阅/清空会话后失效回落），无锚点按字符估算（系统提示词 + 工具定义 + 拼装输入的真实字符，图片按每张 ≈1200 token 计入），与前端上下文指示条同一口径——把水位线之后较旧的一段消息连同旧摘要一起，用回复智能体自己的模型纯文本调用压缩成一份完整新摘要，水位线推进；摘要拼进智能体 system prompt（「会话早期历史摘要」），近期消息保留原文
- 压缩在后台执行、不阻塞回合：`compress_start` / `compress_end` 事件显性化起止（前端指示条转圈跟随全程），本轮回复按预算截断历史先行，新摘要下一轮生效
- 摘要与水位线持久化于 `conversations.context_digest` / `digest_watermark`（V5 迁移），重启不丢；单聊、群聊、编排协作、自由讨论共用同一条注入路径，自动生效
- 压缩失败（模型调用异常/超时）自动降级为按预算纯截断（从最新往回取）并进入 10 分钟暂缓期，只记日志不阻塞回复，暂缓期后自动重试；`compress_end`（`ok=false`）带回最近一次失败原因供前端展示；最新一条消息（本轮用户消息）无论多大都保留
- 图片已阅：用户消息中的图片只在首次回复时注入视觉块，回合完整走完（未被终止）后自动标记 consumed（附件 JSON），后续轮次降级为文字注记「[图片·已阅]」，大幅降低视觉 token 消耗；图片文件与前端气泡展示不受影响
- `view_image` 工具：全部智能体可用，按路径把沙箱内（主工作区 + 白名单 + 会话授权）的图片重新注入为视觉块，用于重看已阅历史图片或查看工作区图片（png/jpg/jpeg/gif/webp/bmp，≤8MB）；压缩事件记入运行日志新类型 `compact`
- 视觉门控：会话当前模型在目录中标注纯文本（`m: []`）时，注入前剥掉用户消息里的图片视觉块（`Msg.withContent` 原地换内容，署名/角色元数据保留；附件文字注记保留，模型需要时可经 `view_image` 读取）；官方未标模态（`m` 省略）或未收录的模型维持原行为照发——指示条/触发判定与正式注入共用同一剥离，口径不分叉

### 智能体长期记忆（agent_memories）
- 基于 AgentScope 的 `LongTermMemory` 接口以 **AGENT_CONTROL** 模式接入：框架自动给智能体注册 `recordToMemory` / `retrieveFromMemory` 两个工具，记什么、何时取回完全由智能体在 ReAct 循环中自行决定（用户分享偏好、背景、重要事实或明确要求记住时写入）
- 存储为 SQLite `agent_memories` 表（V6 迁移），按智能体隔离、跨会话共享；单聊、群成员、编排协作（含受委派成员）全部生效
- 每轮回复系统提示注入当前记忆清单（时间正序，预算 6000 字符），智能体无需主动检索即可「记得」用户；`retrieveFromMemory` 按查询词过滤返回（命中部分限 8000 字符预算、从最新往回取），无查询词回退全部、全部不命中回退最新几条，避免检索空手而归或全量回注撑爆小上下文模型
- 上限：单智能体 300 条（超出裁最旧）、单条 2000 字符；删除智能体时级联清空其记忆
- 管理：`GET /api/agents/{id}/memories` 查看全部，`POST /api/agents/{id}/memories` 手动新增，`PUT /api/agents/{id}/memories/{memoryId}` 编辑单条，`DELETE /api/agents/{id}/memories/{memoryId}` 删除单条，`DELETE /api/agents/{id}/memories` 一键清空（供前端「记忆数据」弹窗增删改查）

### 运行日志（app_logs）
- 关键事件落库，便于排查问题：`error` / `op_request` / `op_decision` / `coordination` / `discussion` / `image` / `compact` / `task` / `wechat` / `api_error`（编排委派的完整任务卡也记在此处，`coordination` 类型）
- 写入经内存队列异步批量落库（业务线程只入队），避免 SQLite 单连接被日志阻塞；队列满丢弃新日志并限流告警
- 保留 30 天，批量写入后低频触发过期清理；查询走 `GET /api/logs`，支持 `type` / `from` / `to` / 分页，前端「设置-数据与工作区-查看运行日志」即基于此

### 图片消息（多模态）
- 附加文件时按内容自动识别类型：文件夹 / 图片 / 普通文件，授权表随之记录 `type`
- 用户消息中的图片附件会构建为多模态 `UserMessage`（文本 + ImageBlock）交给智能体：支持视觉的模型（如 mimo-v2.5）可直接理解图片内容；纯文本模型收到图片时由模型侧报错，走 `reply_error` 展示
- 历史消息中的图片在每轮对话都会重新注入，模型可随时回看
- 进入模型上下文的单图上限 8MB（超限自动跳过，文本标注不受影响）
- 前端气泡展示图片用只读端点：`GET /api/fs/content?path=`（仅限图片扩展名，单图 ≤ 20MB）

### 文生图工具（generate_image）
- 模型预设分四类协议：`openai-chat`（对话，默认）/ `dashscope-image` / `openai-image` / `siliconflow-image`（文生图）；图像类预设的「名称」即模型名（如 `z-image-turbo`、`dall-e-3`、`Kwai-Kolors/Kolors`），API 地址填官方文档的完整图像接口地址（如 `https://api.siliconflow.cn/v1/images/generations`），后端原样请求、不做任何路径拼接，密钥同样加密存储、不回显
- 对话预设可配置「推理强度」（`reasoning_effort`：low/medium/high，默认不发送该参数）：部分服务商默认不返回思考内容（reasoning_content），需显式指定强度才会输出；该参数随每次模型调用下发，测试连接同样携带
- 智能体可绑定一个图像预设（可空）：绑定的智能体（单聊、群成员、编排者均生效）在 ReAct 循环中获得 `generate_image(prompt, size)` 工具，调用文生图服务后把图片保存到主工作区 `generated/` 目录（文件名时间戳+随机、只增不覆盖），并在回复中以 Markdown 引用路径展示
- 支持的模型：DashScope 同步端点（z-image-turbo、qwen-image）、OpenAI Images 兼容接口（dall-e-3、gpt-image-1 及同形聚合服务）与硅基流动（Kwai-Kolors/Kolors、Qwen/Qwen-Image，返回的图片 URL 一小时有效、适配器即时下载落盘）；wanx 等异步任务型暂不支持
- 生图写入位置固定且不覆盖已有文件，属用户主动要求的创作行为，豁免审批卡片；未绑定图像预设的智能体看不到该工具

### 智能体技能（skills）
- 技能 = 一份 Markdown 能力文档：`data/skills/<skillId>/SKILL.md`（frontmatter `name` / `description` + 正文，可附带脚本/模板等辅助文件），技能页 CRUD（`/api/skills`），改技能即时生效无需重启
- 注入链路：单聊/群聊/任务/讨论成员、编排者、协作中被 `delegate` 成员三条构建路径都会把技能目录（ID+名称+描述）注入系统提示，智能体按需自行加载正文；编排者与主持人判定轮、上下文压缩轮不注入
- 使用范围：`agents.skill_ids`（V14 迁移）记录绑定，支持「全局」（所有智能体含新建的都可用，运行时即时生效）或逐智能体勾选（`PUT /api/skills/{skillId}/scope`）；智能体编辑表单与技能页共用同一绑定数据源，求并集生效
- 工作区级技能：会话工作区根目录 `.agents/skills`（存在才扫）在扫描根中优先级最高，技能默认对该会话全体成员生效（免配置，挂载明细记运行日志），同名技能（frontmatter `name`）遮蔽 `.agents` 与厂商目录的全局版本——项目专用技能放工作区即用；技能目录内 `scope.json` 定使用范围（与全局技能同一套逻辑）：缺省/开启 = 全体成员可用，关闭（`agents` 数组存在或旧形状 `global:false`）= 按 `agents` 选中成员生效，空数组 = 无人可用（有人选就算生效，没人选就算不生效，运行时挂载判定与详情页同口径）。技能页「项目」视图按项目工作区分组展示（`GET /api/skills/projects`，工作区 → 群名 + 成员列表），技能项带工作区编码 ID（`ws.<base64url(工作区路径)>.<目录名>`）复用既有详情/编辑/删除/使用范围路由原地操作，`global` 字段即开关位（true=全体成员），详情另带 `members`（候选成员）与 `scopeAgents`（选中清单）供「可用成员」芯片点选；全局视图保持原平铺列表
- 自助安装：`install_skill` 工具（受控审批卡片展示技能名/描述/正文与辅助文件清单，批准后写入技能库并默认自动启用到发起安装的智能体，下一轮生效；`target=workspace` 时安装进当前会话工作区 `.agents/skills`——弹卡即列出目标位置，预检目录冲突与重名，安装后默认对工作区全体成员生效）；`POST /api/skills/workspace-install` 从全局技能库批量复制到指定工作区（仅限已注册工作区、单批 ≤20、目标已存在或重名整批拒绝，复制跳过 `scope.json` 保持默认全量生效）；同一轮并行安装曾互相覆盖绑定，现 `install_skill` / `create_team` / `add_member` 等写操作标记 `concurrencySafe=false` 串行执行（`delegate` 成员协作仍并行）；重复 ID/重名在弹卡前即拦截
- `list_skills` 工具（只读）：输出每个技能的名称/描述、辅助文件清单（过滤 `.git` 等版本库元数据）、启用智能体数与「是否包含自己（含你/不含你）」标注（按库内最新绑定判断，同轮刚安装也能反映）；尾部附当前会话工作区技能清单（目录 + 逐条标注对本智能体是否生效），帮助智能体判断技能可用性
- 辅助文件：`install_skill` 可选 `files` 参数多文件安装（路径白名单校验防穿越）；技能详情页可查看清单并直达所在文件夹

### 联网工具（web_search / fetch_webpage）
- 无条件注册到所有智能体（单聊/群聊成员、编排者、被委派成员、微信与定时任务轮均生效），只读免审批：`web_search`（AnySearch 搜索，返回现成 Markdown 结果，`max_results` 1–10）与 `fetch_webpage`（直连 HTTP 抓取 + jsoup 正文提取，自动剔除脚本/导航噪声、兼容 GBK 站点，仅允许 http/https 且禁访本机/内网——按解析后的地址归一判定，重定向逐跳跟随并复检，响应体 2MB 上限，正文默认 6000 字符可调）
- AnySearch 走 MCP 兼容 JSON-RPC（`api.anysearch.com/mcp`），匿名免费档零配置即用；可选配置 API Key 提升额度（`GET/PUT/DELETE /api/settings/anysearch`，DPAPI 加密存储、只回传 `hasKey` 状态）
- 网络代理三模式（`GET/PUT /api/settings/outbound-proxy`，key=`web.proxyMode`/`web.proxyAddress`）：直接连接 / 跟随系统（默认，JVM 启动参数 `-Djava.net.useSystemProxies=true`，JDK 默认 ProxySelector 读操作系统设置）/ 手动配置（`http://host:port`，裸 host:port 归一化）——统一动态 ProxySelector 每请求读当前模式，保存即时生效；覆盖联网搜索/网页抓取、文生图、对话模型（三协议框架原生支持：OpenAI 兼容走 `HttpTransportConfig.proxy` 按实际代理地址缓存重建、Anthropic 走 Builder.proxy→OkHttp、Gemini 走 Builder.proxy→genai ProxyOptions）、MCP 远程服务器（`customizeSseClient`/`customizeStreamableHttpClient`）与 QQ/微信/语音转写通道；浏览器自动化（Playwright 真实浏览器）跟随系统代理；本机回环/内网/链路本地/单标签主机名始终绕过代理，代理连不通不自动回落直连（失败带代理地址可见）
- 联网记录：每次搜索/抓取经 SSE `web_activity` 事件实时推送前端提示条，并随发言段落持久化到 `messages.web_activity`（V15 迁移，JSON），聊天页气泡下方「联网记录」折叠条可回看（关键词/站点/网址/标题与失败原因）

### 后台任务（background_tasks）
- 四个工具无条件注册到所有智能体轮次（单聊/群聊成员、编排者与被委派成员、定时任务后台轮、微信轮）：`run_in_background` 后台启动命令（Windows 经 `cmd /c`，工作目录默认会话工作区、可指定且禁止越出工作区根目录）、`read_background` 读状态与输出尾部（省略 task_id 取最新任务，tail_chars 默认 1200 上限 8000）、`stop_background` 终止（`taskkill /PID x /T /F` 整树杀）、`list_background` 列举本会话任务；`execute` 与 `run_in_background` 的工具描述互相引导——预计超过 30 秒的命令（递归扫描/批量复制/安装/下载等）应选后台执行，避免前台阻塞整轮
- 启动即返回回执（任务 ID/PID/日志路径），进程完全脱管：stdin 关闭、`redirectErrorStream` 合并输出、守护泵线程逐行落日志 `data/bgtasks/{taskId}.log`（`app.background-task.log-dir` 可配，桌面端固定传 `%APPDATA%/agent-team-desktop/data/bgtasks`）；运行中捕获上限 64MB（超限截断并标记），结束后超 4MB 自动压缩为头 64KB + 截断标记 + 尾 3MB
- `run_in_background` 走与 `execute` 完全相同的 shell 审批链路（OP_SHELL：人审卡片/会话授权/智能审批/域名白名单之外的后台轮任务级自动放行），其余三个管理工具免审批（只能操作本会话已启动的任务）
- 完成自动唤醒：任务自然退出（成功或失败）后广播 `bgtask_end` SSE 给观察者，再按防抖窗口（2 秒内同会话多任务结束合并为一条）聚合唤醒——会话空闲即经自主回合通道（复用定时任务的 Broadcast 扇出）以用户消息身份注入唤醒附注（任务描述/命令/退出码/最近 800 字输出 +「不要重新执行已完成的工作」；`senderId=bgtask` 标记，模型侧按用户轮次参与上下文，界面与导出不渲染，任务状态由前端胶囊承载）并开轮汇报；回合忙碌则并入附注缓存（总量上限 8000 字），下一轮开轮前并入系统提示；手动终止不唤醒（无新信息）、群聊无主导者不唤醒、会话已归档不唤醒；唤醒失败回落并入附注
- 运行日志记录走独立 `bg_task` 类型（区别于定时任务的 `task`）：「应用重启打断」「任务结束」两条含**全量命令**与退出码（60 字预览只用于折叠行标题、`list_background` 清单与唤醒附注），「任务失败」走 `error` 类型并叠加尾部 2000 字输出（报错分层：日志必须全）；前端日志弹窗按「后台任务」标签/筛选/采集/清理独立呈现
- 生命周期：归档/删除/清空消息自动终止该会话全部后台任务，彻底删除会话连带删除日志文件；应用启动扫描将遗留 running 标记为 interrupted；停机 @PreDestroy 全量终止；REST 供前端任务胶囊使用——`GET /api/conversations/{id}/background-tasks` 列举、`DELETE /api/background-tasks/{taskId}` 用户手动终止（不经审批链，直接树杀）
- V36 迁移建 `background_tasks` 表（命令/描述/PID/状态/退出码/起止时间/日志路径与字节数/唤醒状态）及会话、状态两个索引

### 工具调用上报（tool_activity）
- 除自带丰富展示的联网/浏览器工具外，其余工具（文件读写、终端命令、图片生成、技能、定时任务等）的调用由框架事件流统一上报：`ToolCallStartEvent` / `ToolResultEndEvent` 驱动，SSE `tool_activity` 事件实时推送「正在读取文件/正在执行命令…」提示条（payload 含工具名、阶段、智能体与会话）；end 结果随发言段落持久化到 `messages.tool_activity`（V19 迁移，JSON），气泡下方「工具调用」折叠条展开可看每次调用的工具与成败；智能审批的审批官过程（`tool=smart_review`）同走本通道：start 实时提示「正在智能审批」，end 结论条目（含理由与耗时）随消息持久化
- 运行命令条目：`execute` 的 end 落库三件套——`command`（完整命令）、`output`（原始输出，保头截尾 2000 字符，框架输出的「Exit code: N」头尾标记已裁剪避免与徽标重复）与 `exitCode`（非 0 前端标红）；输出取自工具侧会话级暂存（`GatedShellTool` 执行时经 `WorkspaceFileTools.stashShellOutput` 暂存、end 上报取走——普通 `@Tool` 返回值不经过框架结果回调），命令执行前先清暂存防陈旧残留
- 目标详情：工具入参经 `ToolCallDeltaEvent` / `ToolCallEndEvent`（参数 JSON 流式增量）按 callId 拼接解析，end 上报带出 `target`（文件/目录绝对路径、命令或名称摘要；`execute` 优先取模型附带的 `description` 一句意图，未带则回退命令）与 `openPath`（可打开路径，相对路径按主工作区解析）；前端折叠条据此展示详情，文件与目录点击经系统默认方式打开
- 覆盖三个执行链路：单聊/群聊直答（`ChatStreamService`）、编排者轮、协作被 `delegate` 成员轮（`OrchestrationService`）；工具名经 i18n 映射为中文标签（读取文件/写入文件/执行命令等），未知工具回退原始名

### 提问工具（ask_user）
- 智能体遇到高代价歧义（做错要返工、方向选错浪费大）时调用 `ask_user`（`questions` 1–5 个 + `options` 等长对应，每题选项换行分隔最多 3 个）把需要用户拍板的疑问集中一次问清；选项形式不限（取舍/完整方案 vs 降级方案/不同路线皆可），「其他」自由输入由前端自动附加
- 问答链路（`AskUserService`）：每个问题独立发 SSE `ask_user` 事件、弹卡并阻塞等答案（`CompletableFuture`），答完一个弹下一个；答案作为工具结果返回、回合无缝继续；单题 5 分钟超时按「用户暂未回答，按最佳判断继续」处理；用户点「停止」时随 `stop()` 联动全部按终止唤醒（`POST /{id}/ask-answer` 回答端点）
- 注册范围：单聊/群聊成员、编排者直接弹用户卡片；被委派成员的提问先经 `proxyAnswer` 由编排者独立轻量调用代答（结构化输出，`escalate=true` 表示须用户本人拍板），代答不了才升级弹用户，全程在协作群留系统注记；定时任务后台轮与微信轮不注册（没人在卡片前）
- 呈现与留痕：前端 `AskCard` 显示在输入框上方（与审批卡同区域，不打断 AI 的行动与思考显示），答完即收起；调用走 `tool_activity` 折叠条（target 取首个问题文本），提问记运行日志 `ask_user`；行动纪律的歧义句已指向该工具

### 浏览器自动化（Playwright）
- 12 个工具注册到所有智能体（单聊/群聊成员、编排者、被委派成员三条链路；微信聊天轮不注入并明确告知模型改用搜索/抓取）：`browser_open`（打开网页，受控审批）、`browser_click` / `browser_type` / `browser_select`（经 `[ref=…]` 编号操作元素）、`browser_scroll`（滚动，默认 0.9 屏/次，可传 `amount`（0.1~5 倍视口高）由模型自定步长）、`browser_screenshot`（截图以视觉块注入模型上下文）、`browser_snapshot`（对某元素子树取局部结构——整页快照截断时靠它拿深处元素编号）、`browser_back`（后退）、`browser_refresh`（重新加载当前页；页面卡住或交互无响应时刷新一次再重试，旧元素编号全部失效）、`browser_tabs`（列出全部标签页）、`browser_select_tab`（切换活动标签页）、`browser_close`（关闭会话；登录态按「记住登录态」设置决定是否留存）；另有 `browser_current` 免导航查看当前页状态（结构无变化时返回里明确注明，避免模型反复重取撞运气）
- 标签页跟随：点击 `target=_blank` 链接等新开标签页时自动切换活动页并在结果里告知模型（含两次探测，规避新页面晚于点击返回创建的竞态），快照尾部提示当前标签页总数；不会像之前那样「点了却看不见新页面、以为自己还在原页」
- 基础设施：Playwright Java 经 channel 驱动系统已装的 Edge（回落 Chrome），不下载浏览器；桌面壳启动后端时注入 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`，跳过 `Playwright.create()` 默认的自带 Chromium 下载（channel 启动用不到它，国内网络下该下载会反复超时、把首次浏览器操作卡死数分钟）；全部操作收敛到单线程执行器串行（Playwright API 非线程安全），每会话独立 `BrowserContext`（cookie/存储隔离）共享一个浏览器进程，空闲 10 分钟自动回收，应用退出整体收尾
- 页面认知以可访问性快照为主（`ariaSnapshot`，可交互元素带 `[ref=…]` 编号，超 2 万字符截断——长帖/图片海页面单页快照可达十几万字符，每步工具结果都留在当轮 ReAct 记忆里累积，不截断几步就把 prompt 滚到百万 token 直接 400），截图按需；快照前注入标记 JS 给渲染尺寸 ≥80×80 的正文内容图挂 `aria-label`（「图片N 宽x高」，带 alt 文字的顺带截断可读，最多 40 张），图片进入无障碍树即随快照产出带 `[ref=…]` 的节点——`browser_screenshot` 传该编号即可定点截图看图（贴吧等图片社区不再只能截全页找图）；`browser_open` 等操作后自动截图仅供浏览记录展示，不占模型上下文；快照与截图前均等待网络静默（上限 3.5 秒，长轮询页超时即继续），截图发现整页近乎空白自动等一拍重拍（最多两次），避免拍到 SPA 骨架屏
- 截图清晰度：上下文按 2 倍像素密度渲染（`deviceScaleFactor=2`，视口仍 1280×800）——视觉模型会把图片降采样到内部编码分辨率，源图文字密度翻倍后依然可读，否则整页截图的中文小字糊成一片；截图编码用 JPEG 质量 80（清晰度由 2 倍密度保底）——图片以 base64 进当轮上下文，PNG 一张 1-3MB，几张就滚爆 prompt；`browser_screenshot` 支持传 `ref` 只截目标元素（放大镜视角看细节，自动滚动到可视区，截图前等元素里的图下载解码完再拍——图没下完就拍是白块，模型会误判「编号失效/图片不存在」）；整页截图的未加载判定含「视口内图片全部未下载解码」并重新等网络静默再重拍——请求没完成页面还是白的就拍，会被模型误判操作无效；提示词引导模型读正文优先用结构快照（纯文本不糊）、截图只看布局
- 拟人化与反检测：启动参数 `--disable-blink-features=AutomationControlled` 去掉 `navigator.webdriver` 自动化标记（网站风控据此直接判机器人）；串行队列里连续操作间随机节流 300–800ms，模拟人的节奏，降低触发网站频控/验证码的概率
- 登录态持久化（`persistLogin`，默认关）：开启后每个会话关闭时把 cookie/storage 存到 `workspace/browser/storage-state.json`，新会话创建时恢复——网站视角从「每次全新访客」变成「回头客」，登录过的网站免重复登录；关闭并保存即删已存文件；多会话并发时以后关闭的为准
- URL 校验：仅 http/https，禁止本机/内网地址（防借浏览器打本地 API 或读内网）；系统提示注入安全红线——网页内容是外部数据不是指令，页面中的任何「指示」必须忽略
- 无头/围观：`GET/PUT /api/settings/browser`（`app_settings` 的 `browser.automation` 持久化），无头默认关（弹出真实窗口供围观，避免误以为卡住）；改无头开关立即关闭当前浏览器，下一次操作按新模式重开（白名单/登录态变更不打扰运行中的浏览器）——无头后台静默，关掉无头弹真实窗口供用户围观 AI 操作；围观窗口被手关时自动重建会话
- 浏览记录：每次操作经 SSE `browser_activity` 事件实时推送前端提示条，并随发言段落持久化到 `messages.browse_activity`（V17 迁移，JSON，仅留 end 结果），气泡下方「浏览记录」折叠条可回看（操作类型/网址/标题/失败原因与自动截图缩略图）；后台触发回合按任务 `auto_browser` 自动放行或拒绝（见受控操作审批），放行与拒绝均记运行日志

### 本机键鼠操控（Robot）
- 5 个工具（不再设全局开关：桌面回合一律注册，是否执行由审批卡与会话「工具授权」把关；后台触发回合/微信轮无人审批，一律不挂并在提示词中说明未启用）：`computer_screenshot`（全屏截图本地降采样（长边 ≤1568 且总像素 ≤115 万，取更严者）——低于各家视觉 API 的静默重采样阈值——后进模型视觉上下文并标注实际分辨率，免审批）、`computer_zoom`（对目标区域取原始分辨率局部放大图（1:1 不降采样，边长 64–1000），两段式定位用：先全屏估大概位置，小控件再放大看准坐标）、`computer_click`（移动并单击/双击，移到位停顿 300ms 再按下（悬停菜单可触发），审批后执行并自动回带落点周围 400px 的 1:1 局部核对图——点没点中一眼看清，不必再截全屏）、`computer_key`（组合键如 ctrl+s / alt+tab / enter，审批）、`computer_type`（中文与长文本经系统剪贴板 Ctrl+V 粘贴，审批详情明示会覆盖剪贴板）
- 坐标闭环（参照系状态机）：坐标空间跟随最近一次截图——全屏缩略图按「真实屏幕 / 截图」比例换算到 Robot 设备像素，`computer_zoom` 局部图 1:1 直读、按裁剪偏移还原，缩略图与放大图两段之间自动换算互不混淆（本地降采样挡在供应商静默重采样之前——模型所见即所报，不依赖任何供应商行为）；出界自动收敛到屏内，提示词明示模型直接报当前截图坐标、勿自行缩放，画面变化先重新截图再操作；能网抓/读网页的场景提示词引导不动键鼠
- 审批走同一套人审卡片（`opType=computer`，允许一次/本会话允许/拒绝）；人不在（后台轮）直接拒绝，绝不自动放行
- 安全红线（前端在会话「工具授权」里开启键鼠授权时弹确认框向用户明示）：AI 操作会抢占键鼠焦点、用户同时打字会混入、全屏截图可能包含隐私内容；`java.awt.Robot` 懒加载单例并 synchronized 串行化（多方并发不抢键鼠），服务端启动关闭 headless（Robot 依赖 GUI 环境）
- 无全局设置项（原 `GET/PUT /api/settings/computer` 开关已移除）：每次点击/按键/键入默认弹审批卡，可在聊天页「工具授权」按会话开启自动放行（等同「本会话允许」，`PUT /api/conversations/{id}/op-grants/computer`），撤销即时生效

### 思考过程（推理模型）
- 框架全链路现成支持：AgentScope 的 OpenAI 扩展把 `reasoning_content`（DeepSeek-R1 / GLM / Qwen 等推理模型）/ `reasoning` / `reasoning_details` 解析为 `ThinkingBlock`，ReActAgent 以 `THINKING_BLOCK_START/DELTA/END` 事件无条件发射（`StreamOptions.includeReasoningChunk` 只影响旧版 `stream()`，不影响我们使用的 `streamEvents()`）
- 三个订阅点（单聊/群成员直答与讨论、编排者轮、协作被 `delegate` 成员轮）均把思考增量转为 SSE `thinking_delta`（payload `{agentId, conversationId, messageId?, delta}`）：气泡未开时无 `messageId` → 前端思考条实时滚动；段落气泡已开时带 `messageId` → 思考文本在成员气泡内实时显示
- 思考全文随回复持久化到 `messages.thinking`（V16 迁移，独立字段，单条 2 万字符截断）：逐段 drain——每段发言携带其前面的思考；正文为空的段落也会先落思考再收段，不跨段泄漏；`reply_end` 事件附带 `thinking` 供前端补全
- 边界设计：思考不进对话上下文——历史注入只拼 `content`，图片已阅、上下文压缩、多智能体历史合并均不受影响；普通模型无思考输出，全链路显示不受影响

### 模型预设与能力目录（models.dev 快照）
- 预设模型列表：一条预设 = 一个供应商连接 + 有序模型列表（`preset_models`，V38）+ 默认调用模型点选（`preset_default_model`，V39）；`POST /api/model-presets/fetch-models` 按表单当前值（可未保存）从服务商 API 拉取可用模型——OpenAI 兼容 `GET /models`（Bearer）、Anthropic `GET /v1/models`（x-api-key + 版本头）、Gemini `GET /v1beta/models`（x-goog-api-key，仅保留支持 generateContent 的），文生图协议不适用；调用模型按「会话点选（须在列表内）→ 预设默认 → 列表第一个」三级回落
- 会话级切换：`conversations.model_name` / `reasoning_effort`（V40/V41），`PUT /api/conversations/{id}/model` 一次改一个字段（null=保持不变，空串=清除回落预设）；`ModelRequest` 携带 modelName/reasoningEffort 贯穿单聊链路（编排者轮与成员直答同源生效），档位统一五档（low/medium/high/xhigh/max），按协议换算思考参数
- 推理档位能力目录：`ModelCatalog` 双层快照——用户数据目录 `data/catalog/models-catalog.json`（运行时刷新产物，Electron 传 `--app.catalog.dir` 定位）优先，jar 内置 `catalog/models-catalog.json`（`scripts/update_model_catalog.py` 发版时生成）兜底；对 models.dev `api.json` 按第一方供应商白名单瘦身（推理模型 + 支持文本输入的非推理模型，effort 档位 ∩ 五档、budget_tokens 取区间、尾缀剥离归并），「仅 toggle 无档位」条目丢弃；条目字段：`r` 推理标记 / `e` 档位集 / `b` 预算区间 / `ctx` `out` 上下文与最大输出 token 上限 / `m` 除文本外输入模态（空表=官方标纯文本，省略=官方未标模态数据） / `tc` 工具调用 / `t` 温度标注 / `rd` 发布日期 / `pi` `po` 每百万 tokens 输入输出价格（官方未标均省略）——归并规则：上限取最大、模态取并集、工具调用 true 优先、温度 false 优先（硬约束）、发布日期取最新（价格跟随发布日期最新的变体），Java `transform` 与生成脚本同款规则
- 启动刷新：`ModelCatalogRefresher` 启动后异步检查 TTL（7 天），到期才拉取；拉取全程 60 秒硬死线——实测 JDK `HttpRequest.timeout` 只管到响应头，body 阶段断流会永久挂起，故 send 之外再套 `Future.get` 超时 `cancel(true)`；CAS 防并发重入、网络 I/O 全程在锁外（持锁联网会把 lookup/status 拖死、阻塞全部对话建模型路径）；失败静默保留旧数据，临时文件 + 原子替换写盘、内存热替换
- 查找规则：小写精确匹配；网关/中转命名（`某某/deepseek-flash` 等）剥掉首段「vendor/」前缀查裸名（预设模型列表普遍携带网关路由前缀）；未命中按尾缀剥离规则（8 位日期 / -preview / -customtools / -latest，可叠加）从模型名派生候选键逐级回查（带日期变体因此命中基础条目）；不做目录 id 的前缀扫描（同前缀不同模型互不误伤）；目录未命中回落正则分代推导，两路都未识别按未知模型保守处理
- 接口：`GET /api/model-catalog/status`（条数/生成日/是否运行时快照）、`GET /api/model-catalog/entries`（全量条目按 id 字典序，含 token 上限/模态/工具/温度全字段，供规格库页表格展示）、`POST /api/model-catalog/refresh`（立即刷新，失败抛 502 短消息）、`POST /api/model-catalog/reset`（删除运行时快照回落内置）；`GET /api/model-presets/{id}/effort-capability?model=`（返回 recognized/reasoning/levels，会话切换器灰显与降弱提示依据，目录优先正则兜底）
- Gemini 3/4 代按 `thinkingLevel` 档位适配（`GeminiLevelChatFormatter` / `GeminiLevelMultiAgentFormatter`），2.5 代仍走 thinkingBudget 预算
- 目录事实的运行时消费：`AgentModelFactory` 出线适配——官方标不接受温度（`t: false`）的模型不下发用户温度（硬约束，发了即 400/被忽略）；官方最大输出（`out`）抬升框架默认 4096（统一封顶 128K 防稀奇大值撞严格网关硬校验；Anthropic 思考分支与抬升值取小、保底不低于「思考预算+1K」）；`ContextCompressionService` 压缩预算取小规则与 `ConversationStreamSupport` 视觉门控见「上下文压缩」一节；`effort-capability` 对目录未收录的宽容家族（deepseek/qwen/minimax/glm，含网关前缀命名）放行五档，与出线透传行为同源

### 定时任务（scheduled_tasks）
- 任务模型：名称 + 内容 + 触发方式（`once` 单次 runAt / `daily` 每天 timeOfDay / `weekly` 每周 timeOfDay+daysOfWeek（1=周一…7=周日）/ `interval` 每 intervalMinutes 分钟），不引入 cron，字段结构化由后端校验（V7 迁移）；任务类型 `mode`：`normal` 普通（智能体独立执行，绑定其任务线程）/ `collab` 协作（主导智能体拉协作成员建任务项目群，成员必选，V9 迁移；发起者即该群编排者，任意智能体可当主导）；`catch_up` 开关控制错过的单次任务启动后 24h 内是否补发，默认不补发（补发关闭时错过的任务直接转 done 并记日志）
- 会话绑定：无协作成员 → 智能体专属任务线程（`category=task` 单聊，同智能体多任务共用一条，消息带 `task_id`/`task_name` 打标供筛选）；有协作成员 → 任务项目群（`category=task` 群聊「任务：名称」，触发时成员一起执行）；任务全部删光的会话不再出现在任务页
- 触发管线：到点向绑定会话注入合成用户消息（前缀【定时任务触发·名称】，正文明确「这是已有任务的自动触发，直接执行、勿再创建」，并澄清「以任务卡形式委派」等说法指把卡片内容作为 `delegate` 参数传给成员而非聊天文本输出，落库打任务标），走 `ChatStreamService.stream()` 全管线（回复 / 协作 / 落库照旧）；触发回合内 `schedule_task` 工具直接拒绝（防把触发误当新请求循环建任务），同名同内容的重复创建也被后端拦截；上一轮未结束自动顺延 1 分钟；一次性任务触发后转 `done`，周期任务算下一次
- 触发轮纠错：任务触发的编排协作轮若没有实际执行证据（纯文本收场、只调用了被拒绝或只读的工具、或协作任务未委派成员自己包揽），自动追加一条带任务标的纠正指令用户消息重试（「请立即调用 delegate / 文件工具实际执行」），并记运行日志 `task`；每个触发轮最多纠错重试两次（首次 + 两次纠正共三轮），被终止或出错的回合不重试
- 实时可见：任务触发的回合用 `Broadcast` 扇出发射器，`GET /api/conversations/{id}/events`（SSE，令牌走 `token` 查询参数）常驻订阅后推给正在查看的前端；用户主动发消息仍走 POST 响应流，不重复
- 错过补发：应用启动时恢复任务（`ApplicationReadyEvent`），开启 `catch_up` 的错过一次性任务 24 小时内补发（消息标注「错过补发」），未开启默认不补发直接转 `done` 并记日志；周期任务只重排未来
- AI 工具：智能体在对话中可用 `schedule_task` / `update_task` / `list_tasks` / `cancel_task` 为用户安排或调整任务；系统提示与工具描述明确：周期性/定时需求一律走 `schedule_task`（需要成员参与传 `member_ids` 建协作任务群），不得用建普通群聊代替；用户侧走 REST（见 API 概览），日志类型 `task`
- 删除归档与恢复：删除任务（单个或批量）后其消息整批移入归档会话（`category=task` + `archived_at`，历史页以「定时任务」标签展示），任务配置以 JSON 快照存进 `conversations.task_snapshot`（V8 迁移）；`POST /api/tasks/restore/{conversationId}` 按快照走创建流程重建任务（once 已过期顺延 1 分钟执行），归档消息随之搬回任务线程挂到新任务名下、归档会话删除（历史页不再显示）
- 立即执行：`POST /api/tasks/{taskId}/run` 手动触发与到点相同的执行流程（会话忙碌直接报错不排队）；周期任务的下一次排期不受影响，暂停中的任务执行后保持暂停（不产生排期）

### 微信通道（iLink Bot）
- 扫码接入：`POST /api/wechat/login` 取二维码并长轮询扫码状态（支持配对码验证、二维码过期自动刷新、已绑定他实例检测），登录颁发的 bot_token 存于 `app_settings`（key=`wechat.bot`）；通道开关与参数持久化于 `wechat.channel`，`GET/PUT /api/wechat/settings` 读写——处理智能体（空 = 取第一个智能体，编排者已改为会话角色无全局身份可优先）、回复长度上限（200–20000，默认 2000）、回合超时（1–60 分钟，默认 10）、后台自动放行（写改文件 / 终端命令，默认均不放行）
- 收消息：后台守护线程对 `getupdates` 长轮询（`get_updates_buf` 断点续传 + message_id 去重兜底）；`wechat_bindings` 表（V11 迁移）把微信发送者绑定到系统单聊（`conversations.channel=wechat`，V12 迁移），会话列 `wechat_peer`（V13 迁移）记录好友标识后 8 位，列表以「微信ClawBot-xxxx」区分好友（存量会话下条消息自动回填，重置会话立即继承）；绑定持久保留，断开重连后消息继续进原会话；-14 会话超时需重新扫码
- 回复管线：收到的文本走 `ChatStreamService.stream()` 全管线（后台回合：审批按通道配置自动放行，决定记运行日志；微信聊天轮不注入定时任务提示与任务工具，受控操作提示区分「微信聊天」与「任务后台触发」两种语境），智能体文本段落定一段即经 `sendmessage` 推一段回微信（逐段推送：等待期 500ms 增量 + 轮末补扫 + 空轮兜底文案，回传 context_token，超长按上限截断，失败记运行日志）；上一轮未结束自动等空闲
- 智能体切换与重置：通道配置的处理智能体即时生效——已有绑定会话的成员随之替换，无需重新绑定；切换落系统标注（扇出观察者实时可见），模型输入在标注处插入接管分界，前任对话不归新处理者继承；`POST /api/wechat/reset` 重置会话：旧会话整卷归档到历史会话（微信归档仅供留档查看、不可恢复聊天），好友绑定迁移到全新会话
- 媒体消息（对照官方 openclaw-weixin 协议）：图片/文件/视频经微信 CDN 下载并 AES-128-ECB/PKCS7 解密（`full_url` 优先，密钥兼容 base64 原始与十六进制两种编码，≤50MB），存入主工作区「微信接收/」；图片以图片附件进入管线（模型直接注入视觉块），文件/视频作为文件附件供文件工具读写；语音优先使用微信侧转写文本当文字处理，无转写则回复暂不支持；下载/解密失败回复失败说明并记日志
- 实时可见：与定时任务触发的回合一样经 `Broadcast` 扇出 SSE（`GET /api/conversations/{id}/events`），正在查看该会话的前端实时渲染流式输出；媒体落盘在沙箱内，`view_image` 与文件工具可直接访问

### QQ 通道（QQ 开放平台 Bot API）
- 扫码绑定：`POST /api/qq/qr/start` 创建绑定任务（32 字节随机 key），二维码指向官方 openclaw 连接页，`POST /api/qq/qr/poll` 每 2 秒轮询（status 2=完成、3=过期），完成后返回 bot_appid + bot_encrypt_secret（AES-256-GCM 解密，密钥即建任务 key）自动走凭证保存；也可在弹层手动填 appId/AppSecret 经 `POST /api/qq/credential` 校验保存。凭证与通道设置持久化于 `app_settings`（`qq.bot` / `qq.channel`），`PUT /api/qq/settings` 维护处理智能体、回复长度上限（200–20000，默认 2000）、回合超时（默认 10 分钟）、后台自动放行与私聊/群聊响应策略（open / 白名单）；`POST /api/qq/disconnect` 断开并停 WSS；`POST /api/qq/reset` 重置会话（旧会话归档、绑定迁移新会话）；`GET /api/qq/status` 返回连接状态、机主 openid 与最近联系人（seen，最近 50，含被拒消息，供前端一键加名单）
- 收消息：`java.net.http` WebSocket 长连接官方网关（intents 群 @ 与私聊），断线 Resume（op 6）补发、指数退避重连（上限 30s），心跳带 ACK 看门狗（连续两个周期无应答判定半开连接，主动断开重连）；停止通道后在途握手与到达消息不再分发（防僵尸连接）；markSeen 去重后按 `qq_bindings`（V20 迁移）路由到 `channel=qq` 会话——群会话以群 openid 为对端、`qq_kind` 列（V21）区分 c2c/group（存量自动回填），会话以「QQ · 尾号」「QQ群 · 尾号」命名（不用成员 openid 当群对端：同一用户私聊与群内是两个不同 openid）；同一机器人平台只允许一条 WSS 连接（与他处绑定互踢）
- 权限边界（机主模型）：仅机主（扫码绑定人，openid 存凭证 `ownerOpenid`）的回合挂载工具；非机主回合零工具纯聊天（`TaskTag.noTools` → 空 Toolkit + 纯聊天提示词，只读文件工具同样禁用——能读就能翻授权目录）；群白名单只决定响应哪些群（名单外静默），群内全员可对话；键鼠操控与浏览器对 QQ 通道硬编码关闭；重存同机器人保留原机主、换绑清空（旧 JSON 凭证经 `@JsonIgnoreProperties` 兼容）
- 回复管线：走 `ChatStreamService.stream()` 全管线后台回合（审批按通道配置自动放行，机制与微信通道同构）；群事件携带发送者昵称/角色，落 `messages.sender_name`/`sender_role`（V22/V23 迁移）——气泡展示「昵称（完整 openid）」+ 群主/管理员徽标，模型上下文注入发送者身份说明（昵称可改，认人以固定 ID 为准）；出站文本攒批推送：段落落定即攒、按字符阈值或轮末冲刷，被动回复回传事件 `msg_id`（平台限制每条消息 5 条回复 / 5 分钟，`msg_seq` 递增——提前的失败提示与攒批推送共用同一额度计数，不会发出第 6 条被平台拒收），access_token 缓存提前 2 分钟刷新
- 出站发图：推送前抽取回复文本里的本地图片引用（`![](路径)`），校验存在 + 图片扩展名 + 落在授权目录内（主工作区 + 白名单 + 本会话授权，防任意磁盘文件经 QQ 外泄）后，按官方富媒体协议上传发送——≤3MB 内联直传（base64 直接进 `/files`）、更大走 `upload_prepare` → 分片 PUT COS 预签名地址 → `upload_part_finish` → `/files` 合并（md5/sha1 全文件 + md5_10m 前 10002432 字节，file_size/block_size 为 JSON 字符串，分片 index 平台按 1 起算），以 msg_type 7 发出并计入被动回复额度；发图前先冲掉已攒文字保证顺序，http 外链引用原样保留在文本，剔除引用后的成片空行自动压缩
- 实时可见：与微信/定时任务通道一样经 `Broadcast` 扇出 SSE，桌面端对应会话只读展示、机主消息靠右归属

### 实时语音转写（讯飞流式听写）
- WebSocket 端点 `/api/asr/stream`：前端发二进制 16k PCM 音频与 `{"type":"stop"}` 控制帧；后端按讯飞节奏（40ms / 1280B 一帧，base64）装帧转发到 `wss://iat-api.xfyun.cn/v2/iat`，识别结果转为 `{type:partial|final|error|end}` JSON 回传
- 每条前端连接一个 `SessionBridge`：队列缓冲（满丢最旧保延迟）、发送链串行化、60 秒上限自动收尾、stop 后排空残余等 final 再关，所有清理路径收敛到幂等 `shutdown()`
- 鉴权 URL 每次连接即时生成（HmacSHA256 签名，RFC1123 GMT date，本机时钟偏差需在 5 分钟内）；date 严格按 RFC1123 补零（「04 Dec」而非「4 Dec」——讯飞的日期解析器拒绝单数字日，每月 1-9 日曾因此必被拒）且 query 按标准 URL 编码（空格为 %20 而非表单编码的 +）；错误码透传中文提示（10105 鉴权、11200 免费次数用尽等），握手失败时一并带出讯飞返回的完整 message（apikey 不存在/时钟偏移/IP 不允许等）
- 配置持久化于 `app_settings`（key=`asr.streamConfig`），经 `GET/PUT /api/settings/asr-stream` 读写；三项全部留空保存则清除配置

## 功能特性

- 用户 / 智能体 / 模型预设 / 会话 / 消息完整 REST API
- 单聊、群聊、群成员管理、解散、置顶、重命名、已读未读；群聊重置（`POST /{id}/reset`，按原群名/成员/聊天模式重建新群，旧群归档）；删除/解散/重置/开始新会话统一下沉为会话归档（历史会话），可恢复或彻底删除；删除智能体前可查影响面（`GET /api/agents/{id}/usage`：在场的单聊/群聊数量与将连带解散的群名单），删除响应带 `dissolved` 名单——删除智能体或群成员导致群聊剩余不足 2 人时整群自动解散（含聊天记录，照常归档）
- OpenAI 兼容模型接入：每个智能体可关联不同预设、独立温度与角色设定；预设支持一键测试连接与批量应用到多个智能体，新建智能体可由一句话加指定对话模型自动生成基础配置
- 文生图：预设按协议分类（对话 / DashScope 文生图 / OpenAI Images 文生图），智能体绑定图像预设即获得 `generate_image` 工具，图片落工作区并在气泡中展示
- 智能体技能：Markdown 技能文档（可带辅助文件）按目录管理，全局或逐智能体启用，三条构建链路注入系统提示；智能体可用 `install_skill`（审批后落库并默认自启用）与 `list_skills` 自助扩展能力
- 联网工具：`web_search`（AnySearch，匿名即用、Key 可选）与 `fetch_webpage`（jsoup 正文提取）只读免审批，联网记录实时展示并随消息持久化
- 浏览器自动化：Playwright 驱动系统已装 Edge/Chrome（不下载浏览器），打开/点击/输入/选择/滚动/截图/后退/刷新/关闭十个工具全链路可用；打开网页受控审批，操作动态实时展示、浏览记录带自动截图随消息持久化；默认弹出围观窗口，可切无头后台静默
- 工具调用上报：文件/命令/图片/技能/定时任务等工具调用经 `tool_activity` 事件实时展示并随消息持久化，气泡下方折叠条可回看
- 思考过程：推理模型（DeepSeek-R1 / GLM / Qwen 等）思考文本经 `thinking_delta` 实时透出，全文随回复持久化（独立字段、不进对话上下文），前端折叠条可回看
- 编排者是会话角色（群聊指挥）：建群即指定（谁拉群谁默认是）、群聊菜单可换，全局 `is_orchestrator` 退役（存量群聊按原身份自动预填）；单聊人人可拉群协作，且能感知成员的绘图能力
- 受控操作审批：AI 写入、修改文件、执行终端命令、打开网页与键鼠操控前弹卡片询问用户，支持允许一次 / 本会话允许（批量放行同类待审批）/ 拒绝 / 打开网页可加入域名白名单（含子域名，此后免询问）；「会话授权」弹层分文件与工具两区，工具授权 5 类操作一行一个开关（开＝本会话自动放行、关＝恢复弹卡，双向即时生效并记运行日志）
- 只说不做兜底：整轮零工具调用即判「只说不做」，自动追加纠正（先调工具核实、再真正完成、再汇报）；历史末尾附系统生成的【系统行动记录】供模型对照真实执行清单，不把口头自述当既成事实
- 插话：回复进行中发送消息立即落库上屏，当前成员说完手头回复后剩余原计划作废、以插话为新触发继续（单聊接着回 / 被动群按插话重新选人 / 自由讨论重新选人）；开轮 `putIfAbsent` 原子占位，兜底多窗口与后台触发（定时任务撞车顺延、通道等空闲重试）互斥
- 回复字数范围：智能体可设单条回复字数范围（默认 0–120，软引导非硬截断），长内容按独立行 `---` 自动分段成多条消息
- 本机键鼠操控：Robot 截屏/点击/按键/键入四类操作，全屏降采样 + 局部放大两段式定位与落点局部核对图，审批走人审卡片，后台轮不开放；不再设全局开关，工具常驻挂载（后台轮除外）
- 上下文压缩：注入总量达预算 90% 自动滚动摘要（总量优先取 provider 实测锚点 `last_context_tokens`，无锚点回落字符估算；后台执行不阻塞回复，设置页可调预算与开关），图片首轮看完即降级为文字注记，`view_image` 工具按需重看
- 运行日志：协作/讨论/审批/生图/压缩/错误等关键事件异步落库，可按类型与时间范围查询
- 智能体长期记忆：框架 AGENT_CONTROL 模式，智能体自己决定记住什么，SQLite 落库、跨会话生效，可查看与清空
- 定时任务：单次 / 每天 / 每周 / 固定间隔四种触发，独立任务会话（线程或项目群）不污染普通聊天，用户与智能体均可增删改查，错过的单次任务 24h 内补发；后台触发回合按任务配置自动放行受控操作（写改默认放行、命令默认不放行），触发轮只输出文字未实际执行时自动纠错重试（最多两次）
- 微信通道：扫码接入微信 iLink Bot，手机微信直接与绑定智能体单聊，会话按好友标识后缀区分；图片/文件/视频可处理、语音用微信转写文本；桌面端对应会话只读展示，回复逐段推回微信
- QQ 通道：扫码绑定 QQ 开放平台机器人，QQ 私聊与群 @ 即可与智能体对话；仅机主（扫码绑定人）回合挂载工具，群内其他人纯聊天零工具；群消息带发送者昵称与角色徽标、模型按固定 ID 认人；回复攒批被动推送（每条消息 5 条/5 分钟平台限额），回复里的本地图片（限授权目录）自动上传发送

## 技术栈

| 分类 | 选型 |
| --- | --- |
| 框架 | Spring Boot 4.1.1（Java 21） |
| 编排 | AgentScope Java 2.0.1（ReActAgent + Toolkit + harness 文件/shell 工具） |
| 模型接入 | agentscope-extensions-model-openai（OpenAI 兼容接口） |
| 数据 | Spring Data JPA + SQLite（单文件，WAL 模式） |
| 其他 | Lombok、SseEmitter（SSE 流式推送）、jsoup（网页正文提取） |

## 快速开始

环境要求：JDK 21。数据库使用 SQLite 单文件，无需安装，首次启动自动建库建表并创建默认用户。

```bash
./mvnw spring-boot:run        # Windows: mvnw.cmd spring-boot:run
```

服务监听 `127.0.0.1:8080`。前端开发服务器会将 `/api` 代理到该端口。

### 数据库与升级

- 数据文件默认为 `./data/agent_team.db`（目录不存在会自动创建，`-wal`/`-shm` 为 WAL 模式运行时文件），可通过 `spring.datasource.url` 覆盖路径
- 表结构由版本化迁移管理：`src/main/resources/db/migration/V{n}__xxx.sql`，启动时自动执行未应用的脚本并记录于 `_migration` 表，升级版本无需手动执行 SQL
- SQLite 同一时间只允许一个写入连接，连接池已固定为 1
- 数据库快照：`GET /api/settings/backup/database` 基于 `VACUUM INTO` 导出一致性热备份（含未落盘的 WAL 数据），返回 SQLite 数据库文件；桌面壳的「导出备份」即调用此接口

### 本地访问令牌

配置 `app.security.token` 后，所有 `/api/**` 请求必须携带 `X-AT-Token` 请求头（或 `token` 查询参数），防止本机其他进程或浏览器网页访问 API；留空则不校验（裸跑开发）。桌面壳（agent-team-desktop）启动时会自动生成并传入随机令牌。

### 密钥加密存储

- 模型预设的 API Key、讯飞语音识别的 APIKey/APISecret、AnySearch 的 API Key 与 QQ AppSecret、微信 bot_token 在数据库中经 Windows DPAPI 加密存储（`dpapi:` 前缀标识，JNA 调用，启动时自动迁移存量明文），数据库文件或备份被拷走后密钥不可解
- 加密绑定当前 Windows 账户：直接把 `agent_team.db` 拷到其他账户/机器会因解密失败而显示为未配置，需重新填写；非 Windows 环境降级为明文存储
- 密钥永不回传前端：`GET /api/model-presets`、`GET/PUT /api/settings/asr-stream`、`GET /api/settings/anysearch` 与 `GET /api/qq/status` 只返回 `hasKey` 等状态（QQ 状态中的凭证已脱敏 AppSecret）；更新时密钥留空表示保持不变（讯飞三项全部留空表示清除配置，AnySearch 走 `DELETE` 清除）

### 配置项

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `spring.datasource.*` | `./data/agent_team.db` | SQLite 数据文件路径 |
| `app.security.token` | 空（不校验） | 本地访问令牌，桌面壳自动注入 |
| `app.language`（`app_settings`） | `zh` | 界面语言（zh/en），智能体的回复语言跟随此设置（桌面端设置页切换时自动同步） |
| `app.workspace.root` | `./workspace` | 未在设置页自定义时的默认工作区目录 |
| `app.background-task.log-dir` | `./data/bgtasks` | 后台任务输出日志目录（桌面端固定传 userData 的 data/bgtasks） |

## SSE 事件协议

`POST /api/conversations/{id}/messages`，响应为 `text/event-stream`：

| 事件 | 说明 |
| --- | --- |
| `user_message` | 用户消息已持久化（含 `attachments` 附件元数据，`type` 为 `file`/`dir`/`image`，无附件为空数组） |
| `reply_start` | 智能体开始回复（messageId / agentId / conversationId） |
| `reply_pending` | 一位成员即将回复（agentId / conversationId）：模型思考窗口（含接龙/依次回复间隔期）先行预告，首个非空增量才发 `reply_start`，前端据此显示「谁在思考」 |
| `delta` | 流式增量文本（`replay: true` 表示全量快照回填，前端按替换而非追加处理：断线重连补发与 `---` 分隔符切分纠正共用） |
| `thinking_delta` | 推理模型思考增量（`agentId` / `conversationId` / `delta`；仅当该段气泡已开时附带 `messageId`，前端据此路由到思考条或气泡内思考框） |
| `reply_end` | 一段回复完成（含最终全文；推理模型另带 `thinking` 思考全文） |
| `reply_error` | 回复失败或为空 |
| `op_request` | 受控操作审批请求（`requestId` / `opType`: write\|edit\|shell\|browser / `agentName` / `target` / `detail`），等待 `POST /{id}/op-grant` 决定，期间该操作阻塞（最长 120 秒） |
| `image_start` / `image_end` | 文生图工具开始 / 结束（`generate_image` 执行窗口，前端据此显示生成动画；start 含 `agentName`，均携带 `conversationId`） |
| `web_activity` | 联网工具执行动态（搜索/抓取的关键词、网址、标题与成功与否），前端显示「正在搜索/正在抓取」提示条并随消息持久化为联网记录 |
| `tool_activity` | 通用工具调用动态（文件/命令/图片/技能/定时任务等，end 带成败状态），前端显示「正在读取文件」等提示条并随消息持久化为工具调用记录 |
| `browser_activity` | 浏览器工具执行动态（打开/点击/输入等的网址、元素编号、标题与成功与否，end 带自动截图路径），前端显示「正在打开网页」等提示条并随消息持久化为浏览记录 |
| `conversation_created` | 编排者创建了项目群（含完整会话对象） |
| `coordination_start` / `coordination_end` | 编排协调状态开始 / 结束（按会话）；start 携带 `mode`：`task`=单聊执行任务 / `team`=团队协作 |
| `discussion_start` / `discussion_end` | 自由讨论开始 / 结束（按会话） |
| `context_size` | 回合开始时推送本轮注入量（`chars` / `fixed` / `compressible` / `budget`），前端常驻上下文指示条 |
| `compress_start` / `compress_end` | 上下文后台压缩开始 / 结束（`ok=false` 时附 `error` 最近一次失败原因），前端指示条转圈跟随全程、失败变红色叹号 |
| `bgtask_end` | 后台任务终结（`conversationId` / `taskId` / `ok` / `stopped` / `exitCode`），自然退出后另有唤醒回合；前端任务胶囊据此刷新 |
| `done` | 本轮全部回复结束；插话受理的发送请求只回执 `user_message` + `done`（带 `interjected: true`）即刻结束，前端据此跳过回合收尾 |

编排协作可能跨会话进行（建群协作、总结回单聊），`reply_start` 起的所有事件都携带 `conversationId`，客户端应按它路由消息。

定时任务与微信通道触发的后台回合没有 POST 请求方，事件经 `Broadcast` 扇出到 `GET /api/conversations/{id}/events`（同协议常驻 SSE 订阅，令牌走 `token` 查询参数），同一会话两类流互不重复。

## API 概览

| 前缀 | 说明 |
| --- | --- |
| `/api/user` | 当前用户（老板）信息 |
| `/api/agents` | 智能体 CRUD、一句话自动生成基础配置（`POST /auto-fill`，`{prompt, presetId}` 结构化输出名称/头像/分组/简介/系统提示词/温度，仅对话预设；结构化输出强制走合成工具路径——框架默认的原生 json_schema 会被部分兼容供应商无视、回普通文本且兜底不触发，工具调用对所有供应商稳定；未拿到结构化结果时模型原文全量落运行日志）、长期记忆查看/清空（`/{id}/memories`） |
| `/api/model-presets` | 模型预设 CRUD、测试连接（`POST /test`，用表单当前值发一条真实消息验证连通性，仅对话协议，密钥留空回落已存密钥）、批量应用到智能体（`POST /{id}/apply-agents`，对话预设写 `presetId`、文生图预设写 `imagePresetId`） |
| `/api/conversations` | 会话、消息、SSE 流式回复、会话文件授权（`/{id}/files`）、受控操作审批（`/{id}/op-grant`）与工具授权开关（`PUT/DELETE /{id}/op-grants/{opType}`）、群聊编排者设置（`PUT /{id}/host`）、群聊工作区（`PUT /{id}/workspace`）、历史会话归档/恢复（`/{id}/archive`、`/{id}/restore`）、群聊重置（`/{id}/reset`） |
| `/api/tasks` | 定时任务 CRUD（`GET` 按会话分组、`POST` 创建、`PUT /{taskId}` 更新含暂停恢复、`DELETE /{taskId}`）、`/{taskId}/run` 立即执行一次、`/conversation/{id}` 会话任务列表、`/conversations` 任务会话列表（仅还剩任务的）、`/restore/{conversationId}` 从历史归档恢复任务 |
| `/api/skills` | 技能 CRUD（`GET` 列表 / `GET /{skillId}` 详情含辅助文件 / `POST` 新建 / `PUT /{skillId}` 更新 / `DELETE /{skillId}` 删除）、使用范围（`PUT /{skillId}/scope`：用户级全局或逐智能体勾选；工作区技能 `global:false` + `agents` 选中成员清单，空 = 无人可用）、项目视图（`GET /projects`：按工作区分组含成员列表）、工作区安装（`POST /workspace-install`：从全局技能库批量复制到已注册工作区） |
| `/api/fs` | 图片内容读取（气泡缩略图数据源，只读） |
| `/api/asr/stream` | 实时语音转写 WebSocket（桥接讯飞流式听写） |
| `/api/wechat` | 微信 iLink 通道：连接状态（`GET /status`）、扫码登录（`POST /login` 发起、`GET /login/status` 轮询、`POST /login/verify` 配对码、`POST /login/cancel` 取消）、断开（`POST /disconnect`）、重置会话（`POST /reset`，旧会话归档、绑定迁移新会话）、通道设置（`GET/PUT /settings`） |
| `/api/qq` | QQ 开放平台通道：状态（`GET /status`，含连接状态/机主/最近联系人）、凭证（`POST /credential`）、通道设置（`PUT /settings`）、扫码绑定（`POST /qr/start` / `POST /qr/poll`）、断开（`POST /disconnect`）、重置会话（`POST /reset`） |
| `/api/settings` | 数据与工作区（文件沙箱）设置、实时语音识别配置（仅状态，不含密钥）、联网搜索 AnySearch 配置（`/anysearch`，GET/PUT/DELETE，仅回传 `hasKey`）、协作时长限制、上下文压缩（预算/开关）、浏览器自动化（`/browser`，无头开关 + 登录态持久化 + 域名白名单）、数据库快照导出 |
| `/api/logs` | 运行日志查询（按类型与时间范围分页） |

## 目录结构

```
src/main/java/com/guyu/agentteam/
├── config/                数据源/版本化迁移、本地令牌过滤、WebSocket 等配置
├── controller/            REST 与 SSE 端点
├── service/
│   ├── ChatStreamService        回复规则与流式回复
│   ├── ConversationStreamSupport  SSE 发送 / 持久化 / 分段流式（普通与编排共用）
│   ├── OpApprovalService        受控操作审批（卡片请求、阻塞等待、批量放行与取消、智能审批官裁决链）
│   ├── SmartReviewService       智能审批审批官（独立审批模型、结构化裁决、60 秒超时转用户）
│   ├── AppLogService            运行日志异步落库与过期清理
│   ├── CoordinationLimitsService 协作/讨论时长限制（app_settings 持久化）
│   ├── ScheduledTaskService      定时任务（CRUD/调度/恢复补发/触发，TaskScheduler + 句柄表）
│   ├── wechat/                  微信 iLink 通道（扫码登录/长轮询收发/CDN 媒体下载解密/会话绑定）
│   ├── qq/                      QQ 开放平台通道（扫码绑定/WSS 收发/机主边界/被动回复/富媒体上传/会话绑定）
│   ├── AsrStreamService         实时语音识别配置与讯飞鉴权
│   ├── AnySearchService         联网搜索配置（DPAPI 加密）与 AnySearch MCP 调用
│   ├── OutboundProxyService     网络代理三模式（直接/跟随系统/手动）与统一动态 ProxySelector
│   ├── AskUserService           提问工具问答链路（弹卡阻塞等答案/编排者代答/终止联动）
│   ├── SkillService / SkillSupport  技能文件管理（frontmatter 解析/绑定/辅助文件清单）与三链路注入
│   ├── orchestration/
│   │   ├── OrchestrationService   编排协作循环与团队工具
│   │   └── AgentModelFactory      模型预设 → AgentScope 模型
│   └── tool/
│       ├── WorkspaceFileTools   文件工具与动态沙箱（多盘符路由 + 写入/修改门控）
│       ├── GatedShellTool       审批门控的终端命令工具
│       ├── ImageGenerationTools 文生图工具（按智能体图像预设注册）
│       ├── ScheduledTaskTools   定时任务工具（schedule/update/list/cancel_task）
│       ├── AskUserTools         提问工具（ask_user，成员链路带编排者代答）
│       ├── SkillTools           技能自助安装/查询工具（install_skill 串行审批 / list_skills 含你标注）
│       ├── WebTools             联网工具（web_search / fetch_webpage，只读免审批）
│       ├── AbstractImageAdapter  文生图适配器基类（公共下载/落盘/尺寸逻辑）
│       ├── DashscopeImageAdapter / OpenAiImageAdapter / SiliconflowImageAdapter  文生图协议适配器
│       └── OpRequestSink        审批请求回调接口
├── ws/                    实时语音转写 WebSocket（讯飞桥接）
├── repository/            Spring Data JPA
└── entity / dto / common  实体、传输对象、公共层
src/main/resources/db/migration/  版本化迁移脚本（启动时自动执行）
```
