当前 ChatService 实际出站的请求头、可信字段覆盖、问卷/逐题忽略、Stop 与异步回调方向统一见
[Agent 后端转发接口说明](agent-runtime-forwarding.md)。下文保留领域协议与响应帧说明；示意字段不能视为每次都会发送。

一、后端接入指南目标
1.1  让业务系统了解Agent接入除了前端适配外，后端这集成这块需要做哪些事项，以及如何来做
1.2 定义集成接口规范，标准化  

二、整体交互时序图

集成事项：
2.1 、提供意图描述，关键词、样例等
【例子】：
     **智能问数**
    • 目标：回答涉及数值、统计、趋势、对比、排名、报表等数据查询。
    • 典型关键词：多少、预测、增长、下降、最多、最少、收入、销毛、成本、求和、TOP、率、占比、金额、数值、排序、降序、升序。
【示例】
用户输入：沙特24年3月无资源单工时被一层驳回最多的项目
输出：{"intentType":"智能问数"}
【输出要求】
    • 按JSON格式输出，仅输出一个服务类型（如 {"intentType":"智能问数"}、{"intentType":"知识助手"}、{"intentType":"深度研究"}或{"intentType":"News"}）；
    • 禁止输出任何解释、标点、空格、换行或额外字符。
2.2 、作业系统配置与技能配置


2.3 、API接口定义

入参（示意）
字段名称
类型
是否必填
说明
示例
sessionId
String
否
会话ID，新会话无值
"7207f4a4-f048-4434-9b7b"
query
String
是
用户请求的查询内容
"如何进行话费报销"
.........
 
 
 
 
出参（示意）
说明: 接口分为多帧返回，每帧只返回部分字段
字段名称
类型
说明
示例
contentAgent
String
思考过程与大模型回答的内容，流式返回，思考过程以<thinking>开头，</thinking>结束
首先，我需要明确报销的基本流程和要求，然后针对特殊情况提供指导。
.......
 
 
 
2.4 、卡片信息配置

三、意图开发配置---删掉？
     3.1 登录管理后台，配置意图指令（EX开发人员）---接入场景越多，如何保障意图准确度？
3.1.1  从业务方获取Agent意图的相关信息
3.1.2  登录地址：https://kweuat.huawei.com/eureka/ragWeb/#/prompt ，进入提示词管理，维护元数据、few shot
3.1.3 样例库建设（新问题与样例库相似度高于98%，跳过意图识别）

四、作业系统配置与技能配置操作--合并到配置
4.1 技能配置开发
3.1.1 登录配置后台： kweuat.huawei.com/eureka/aiassistant/#/admin/operatingSystem ，进入技能中心配置管理，录入技能名称、描述等信息
  
   4.2  作业系统配置：
3.2.1 登录配置后台：https://kweuat.huawei.com/eureka/aiassistant/#/admin/operatingSystem  ，进入中心配置管理，录入技能名称、描述等信息

五、卡片配置操作（自定义卡片场景）
   5.1 配置业务Agent卡片
4.1.1 进入配置页面 https://kweuat.huawei.com/eureka/aiassistant/#/admin/operatingSystem  ，进入卡片中心技能配置管理，录入卡片地址

六、接口规范定义
以API的方式提供对接，支持sGov认证、网关认证认证方式，对应API授权给EX项目（APPID：S00000000000000000000000000000961）
6.1 发布平台
API Mall发布（sGov）

	APIG 发布（APIG）

6.2、接口入参
 
接口入参EX会提供下列标准输入，主要覆盖场景：用户在EurekaX前端界面输入、主屏作业系统通过EurekaX通信通道为领域Agent传递作业信息；EurekaX与领域Agent数据交互：如messageid、globaluserid。
输入场景
标准字段
类型
处理逻辑
附件
attachment
list
转换为EDM ID，同时EDM会根据APPID+技能名称作为标签授权，实现对应技能只能获取对应技能相关附件。
对产品的要求：能按EDM ID获取文件，去进行附件处理
用户query
query
string
用户发送的query内容、意图指代不明的澄清信息
对产品的要求：能按query处理用户的自然语言请求，目前仅支持文本类的query
 
messageid
string
用户query生成的message
对产品的要求：按需消费用户message信息
用户工号
w3account
string
对产品的要求：按需消费标准格式w3account
用户身份
globaluserid
string
对产品的要求：按需消费标准格式globaluserid
认证信息
authorization
 
解决EurekaX可调用domainAgent API，不同认证头不一样
API网关：有些支持authorization，有些支持x-hw-id， x-hw-appkey；IAM；SOA
对产品的要求：在HUB端提供对应认证信息及密钥，同时在接收调用响应该认证
主屏页面内容（副屏场景）
metadata
 
解决主屏信息传递问题：前端传入副屏的信息，产品定义从作业系统感知到的信息。
副屏信息由EurekaX透传给DomainAgent；
对产品的要求：按标准通信格式装载信息、Agent可接收主屏/作业系统相关作业信息
 
session id
string
新建会话，生成session id
对产品的要求：按需消费用户会话标识
国际化
lang
 
语言环境：EN/CN
用户选择模式
responde_mode
 string
在HUB对技能配置是否支持模式切换，模式切换内容由EX定义，包括：Fast模式/深度思考模式（fast/deepthinking）
对产品的要求：注册声明是否需要，基于该模式不同，进行不同处理；
 

请求头按照技能配置中鉴权方式的不同具备不同的请求头：
IAM、SOA：Authorization，APIG：X-HW-ID，X-HW-APPKEY
请求体如下：

{
"attachment": [                           // 附件列表，转换为EDM ID，EDM根据APPID+技能名称标签授权
"edmid_001",
"edmid_002"
],
"query": "帮我分析一下最近的资金流向",        // 用户query内容，意图指代不明的澄清信息，目前仅支持文本类
"runId": "run_xyz_789",                   // ChatService生成的可信运行标识；后台异步任务直接复用
"messageId": "msg_abc123",               // 用户query生成的message标识，按需消费
"w3Account": "00961281",                  // 用户工号，标准格式w3account
"globalUserId": "131269512",              // 用户身份标识，标准格式globaluserid
"metadata": {                            // 主屏页面内容（副屏场景），由EurekaX透传给DomainAgent
……
},
"sessionId": "session_xyz_789",           // 会话标识，新建会话时生成
"lang": "CN",                            // 国际化语言环境，枚举：EN/CN
"responseMode": "fast"                   // 用户选择模式，枚举：fast/deep，HUB端配置技能是否支持模式切换
}
 
	6.3、接口出参
出参主要覆盖2种场景：
①前端呈现给用户的信息，如思维链、答案（answer/正文）
②后端需要消费的信息，如拒答场景
前端渲染信息包括：思维链、答案（answer/正文），其中自定义卡片由接入产品方提供渲染卡片，其他场景由EurekaX提供标准渲染组件，由领域Agent提供数据

分类
子类
展示需求
标准字段
类型
图示
代码示意
产品处理逻辑
思维链
思维链整体
思考状态：开始、结束
thinkState
string
略
思维链中开始和结束的标识
思考的时间
thinkTime
string
技能在思维链完成思考和工具执行的时间
思考
思考标题：大脑图标
thinkTitle
string
思维链的思考标题
思考正文
thinkContent
string
思维链的思考正文
工具执行
工具标题：工具执行图片
toolTitle
string
工具执行的标题
工具结果：
toolMatchRes
string
工具执行的结果
答案/answer/正文
MD
流式正文（MD）
content
string
略
大模型回答的内容，流式返回
自定义卡片
是否使用自定义卡片
opencard
string
 
略
配置了自定义卡片配置后，是否想要继续使用标准卡片
opencard：N，表示用标准卡片，不使用自定义卡片
自定义卡片数据1：对象类型
diyCardScene
Object
 
略
透传给业务卡片的结构化数据，由业务系统自定义
自定义卡片数据2：string类型（卡片内部MD）
contentAgent
string
 
略
透传给业务卡片的思考过程与大模型回答的内容，流式返回，思考过程以<think>开头，</think>结束
标准卡片
推荐问
排序id
id
number
按照id升序排序
推荐问显示出来的问题
query
string
用户看到的推荐问的内容
推荐问扩展字段
metadata
object
domainAgent想要添加的扩展字段
发送或复制
type
string
推荐问是直接发送或先填充至输入框
国际化
languageCode
string
国际化：zh_CN、en_US
拒答
拒答
标记是拒答类型
type
 
 
 
标记拒答编码
code
 
 
 
拒答技能ID
agentId
 
 
 
拒答请求id，针对哪条请求拒答的
traceid
 
 
 
拒答原因编码
reasonCode
 
 
 
拒答原因
reason
 
 
 
请求是否触发安全合规限制
recoverable
 
 
 
 
响应报文示例如下：

data: {"think_state": "start", "think_title": "正在分析资金流向", "think_content": "需要先查询近30天的资金流水数据，然后按类别汇总分析..."}

data: {"think_state": "start", "think_title": "调用工具查询", "think_content": "正在调用资金流水查询接口..."}

data: {"tool_title": "查询资金流水", "tool_match_res": "{\"total\": 156, \"amount\": 2300000}"}

data: {"think_state": "stop", "think_time": "2026-08-07T10:30:05Z", "think_title": "分析完成", "think_content": "已获取数据，开始生成回答..."}

data: {"content": "根据分析，"}

data: {"content": "最近30天资金流向如下：\n\n"}

data: {"content": "| 类别 | 金额(万元) | 占比 |\n|---|---|---|\n"}

data: {"content": "| 经营性流入 | 1,523 | 66.2% |\n| 投资性流出 | 890 | 38.7% |\n| 融资性流入 | 680 | 29.6% |\n\n"}

data: {"content": "建议重点关注投资性流出占比偏高的情况。"}

data: {"id": 1, "query": "查看上月资金明细", "type": "send", "language_code": "zh_CN"}

data: {"id": 2, "query": "投资性流出详细分析", "type": "send", "language_code": "zh_CN"}

data: {"id": 3, "query": "生成资金流向报告", "type": "copy", "language_code": "zh_CN"}

data: [DONE]

#### Heartbeat 保活帧

下游可在等待业务结果期间发送合法 JSON 心跳，`type` 必须精确为小写 `heartbeat`：

```text
data: {"type":"heartbeat"}

```

- 现有 `message:` 和裸 JSON 格式同样支持；跨 chunk、连续或与业务帧交错的心跳均被过滤。
- 整帧仅做传输保活，不生成 ChatEvent、不分配 sequence、不作为业务事件推送，也不写入 Event 或历史 Parts。FULL/no-store 行为一致。
- 不刷新或清空待处理正文、思考分段缓存，不结束 SSE，不触发问卷、异步等待或 Run 终态。下游不得把正文、卡片、会话元数据或结束标记混入心跳帧；混入字段也会被忽略。
- 空闲超时仍在原始 chunk 层计时，心跳到达可重置空闲计时；停止心跳后仍受空闲超时保护，绝对总期限不因心跳延长。
- JSON 解析及原有帧容量保护仍先执行，畸形或超大输入不能利用 `heartbeat` 绕过限制。不扩展 `HEARTBEAT`、`ping/pong`、非 JSON 文本或独立 SSE 注释 `: heartbeat` 的处理。
- 异步回调复用相同过滤，并保留回调本身的容量校验。纯心跳不算业务结果，即使指定 `REPLACE` 也不清空已有正文或 Parts；回调请求的任务终态仍按原协议处理，不能用终态回调代替连接保活。
- 此规则仅针对 DomainAgent 下游帧，不改变前端 WebSocket 心跳、Relay、Execution 续租或 Stop。

#### 独立 Think/Tool 帧

以下 camelCase 格式是独立思考和工具事件的标准化入口，`type` 大小写敏感：

```text
data: {"type":"think","thinkState":"start","thinkTitle":"正在分析","thinkContent":"我理解"}

data: {"type":"think","thinkContent":"您希望分析销售数据"}

data: {"type":"think","thinkState":"stop","thinkTime":"2026-10-08T02:41:49Z","thinkTitle":"分析完成","thinkContent":"已获取数据，开始生成回答..."}

data: {"type":"tool","toolTitle":"glob","toolMatchRes":"[]"}
```

- `type=think` 映射为 `runtime.thinking`，保留 `type/thinkState/thinkTitle/thinkContent/thinkTime`，并增加 `source=domain-agent/sourceType=think`。识别精确的 `start/stop`，以及状态缺失、null 或空白但有非空字符串内容/标题的增量帧；不合格式时沿用原兜底。
- `type=tool` 且 `toolTitle` 为非空字符串时映射为 `runtime.tool`，保留 `type/toolTitle/toolMatchRes`，增加 `source=domain-agent/sourceType=tool`。`toolMatchRes` 保持原 JSON 类型；示例的 `"[]"` 是字符串，不是数组。
- 可选字段缺失/null 时省略，其余值原样保留并按现有业务字段规则递归脱敏；不应用未知事件的诊断截断，不透传未知顶层字段。帧大小及异步回调容量限制不变。
- payload 不新增 `status/title/text/toolName/inputPreview` 别名；不合并输入帧、不补造开始/结束事件，不根据 `thinkTime` 改写服务端事件时间。
- 同帧携带其他字段时按“元数据 → 新思考/工具事件（替代该帧旧 state 展示事件）→ 既有结构化事件 → 正文 → 完成信号”处理；问卷、拒答及异步控制仍优先。思考或工具本身不生成正文、等待或终态。
- 上方旧示例中的无 `type`、snake_case 帧不属于本次新增映射，继续按原规则处理；`state=THINKING` 和正文 `<think>` 协议保持不变。

历史 Part 的已有展示列由组装器派生，不重复写回 payload：

| Part | contentText | title | status |
|---|---|---|---|
| THINKING | 优先非空 thinkContent，其次 thinkTitle | 系统默认“思考过程”，不提取 thinkTitle | start→STARTED、stop→COMPLETED、增量→STREAMING |
| TOOL | toolTitle | 工具调用 | STREAMING（展示默认值，不证明工具仍在运行） |

DomainAgent `type=think` 新生成的 THINKING Part 展示 `title` 统一使用系统默认“思考过程”，不再将下游 `thinkTitle` 写入该列。`payload.thinkTitle` 和 `contentText` 保持完整，Event、WebSocket及Resume中的原始标题不变；不回填旧历史或改写已有分享快照。

FULL 下 Event 的 `payload_json` 保存精简字段；assistant 保存时 THINKING/TOOL Part 的 `payload_json` 保留同一 payload，并增加已有 `serverTimestampMs`。每帧独立成 Part，默认可见、可折叠，历史、Event Resume 和新建分享保留原字段；不拼入 assistant 正文。思考仍参与既有历史正文分段，snapshot 和拒答清空优先级不变。no-store 下仅实时推送，不扩大业务留存或补发保证。异步回调复用相同映射，不回填旧 Event、Part 或分享快照。

工具结果中普通文本的路径、文件名等不属于敏感字段名脱敏，可能进入历史及分享；下游应控制其内容。完整推送和历史例子见 [WebSocket 手册](websocket-response-examples.md#domain-think-tool)。

#### URL 卡片的移动端地址

DomainAgent 的 `cardUrl` 卡片帧可以同时携带可选的 `mobileCardUrl`：

```text
data: {"cardUrl":"https://example.com/web/card.js","mobileCardUrl":"https://example.com/mobile/card.js"}
```

该帧只产生一条标准事件：

```json
{
  "type": "runtime.card",
  "payload": {
    "source": "domain-agent",
    "sourceType": "cardUrl",
    "cardType": "url",
    "cardSources": ["cardUrl"],
    "cardUrl": "https://example.com/web/card.js",
    "mobileCardUrl": "https://example.com/mobile/card.js"
  }
}
```

- 两个地址同时保留；不根据请求 `channel` 替换 `cardUrl`，服务端不加载卡片地址。
- `mobileCardUrl` 缺失或 null 时省略；字符串原样保留，包括空字符串。移动端优先使用有效的移动端地址，缺失或无效时沿用原卡片处理策略。
- 历史消息接口可通过独立默认关闭的[只读补齐配置](frontend-integration.md#历史移动卡片地址补齐)，
  按消息 skillId 为缺少移动地址的 URL 卡片提供环境兜底；该配置不改变本节的下游标准化、实时事件、Resume 或分享。
- 新字段是附加信息，不加入 `cardSources`，不改变原有分类；混合卡片仍沿用原规则。仅有 `mobileCardUrl` 不会新增 URL 卡片识别。
- FULL 模式下通过现有事件及 Part 保存机制进入历史、Event Resume 和新建分享快照；no-store 仍只实时推送普通业务卡片。异步回调复用同一标准化规则。
- 不回填旧历史或已有分享快照；移动端脚本的可访问性及实际渲染需前端联调。

### 6.4、Ask User 问卷与答案续跑

DomainAgent 通过当前 HTTP 流返回独立问卷帧，使用与 Relay 相同的问卷结构：

```text
data: {"type":"approval-request","approval_id":"approval_001","operation_type":"questionnaire","mode":"questionnaire","message":"请补充分析范围","questions":[{"question":"请选择分析期间","options":[{"label":"本月"},{"label":"上月"}],"multi_select":false}]}
```

- 精确识别 `type=approval-request + operation_type=questionnaire`；`approval_id` 必须是非空字符串且最多128码点，
  `questions` 必须非空且每个 `question` 为唯一、非空字符串。畸形问卷是协议错误，不降级成普通卡片。
- 转为 `runtime.card(source=domain-agent, sourceType=approval-request)`，保留问卷业务字段并脱敏。
  当前 HTTP 流在问卷帧结束，后续帧（包括同一 chunk 内的后续帧）不再消费。
- 问卷同帧可以携带下游 `sessionId`，ChatService 会先按普通响应规则输出会话元数据，再处理问卷卡片。
  等待提交使用更新后的下游会话 ID，使 Run、Binding、Interaction 及后续答案请求保持一致；
  事件外层 `sessionId` 仍是 ChatService 会话 ID。缺失、null 或空白值不覆盖已有有效下游会话 ID。
  同帧 `traceId/messageId` 等继续按现有元数据规则处理；FULL 保存相应事件，no-store 仅沿用运行状态同步，
  不扩大业务事件留存范围。
- ChatService 保存此前正文、问卷及 Interaction，以 `run.waiting_user` 收口；不是 `run.completed`，
  也不是后台异步任务。Binding 保持 ACTIVE，HTTP、执行心跳和本机运行许可释放。
- 普通卡片不会触发等待；异步任务结果回调不允许包含问卷控制帧。

前端回答或忽略后，ChatService 向**相同的 chat HTTP 地址**发送控制请求。仅本次提交的业务 metadata
展开到顶层，不继承前一轮；显式提交的 `sceneParam.docList` 沿用直连结构校验，不重发普通 query、标准附件或 messages：

```json
{
  "type": "approval-response",
  "runId": "run_B",
  "messageId": "msg_original_user",
  "sessionId": "原Binding.runtimeSessionId",
  "skillId": "原Binding的DomainAgentId",
  "request_id": "approval_001",
  "approved": true,
  "scope": "once",
  "questionnaire_answers": {
    "label": {"请选择分析期间": "本月"},
    "ignore": false
  }
}
```

单选及自定义回答为字符串，多选为字符串数组。未使用逐题忽略明细的旧请求中，手动忽略与自动忽略都发送
`approved=false, questionnaire_answers={"ignore":true}`。`approved` 只表示本次回答或忽略，
不是给下游授予额外业务权限。`request_id` 来自持久化的 `approval_id`，其余关联 ID 来自可信
Run/Interaction/Binding，不接受客户端 metadata 覆盖。Cookie 仅来自本次续跑 HTTP 请求头。

DomainAgent 与 Relay 问卷统一支持可选的逐题忽略明细。前端在 `questionnaireAnswers.ignoredQuestions`
提交列表，ChatService 仅将字段名映射为 `questionnaire_answers.ignored_questions`，保留条目和顺序：

```json
{
  "approved": true,
  "scope": "once",
  "questionnaire_answers": {
    "label": {"请选择分析期间": "本月"},
    "ignore": false,
    "ignored_questions": [{"question": "请选择部署环境", "reason": "USER"}]
  }
}
```

- `question` 精确匹配原问卷文本，`reason` 仅支持 `USER/TIMEOUT`；不能重复、未知或与答案重叠。
- 逐题提交使用 `approved=true`，允许只有忽略列表；没有有效答案时省略下游 `label`，保留 `ignore=false`。
- 整份忽略仍使用 `approved=false + ignore=true`，可附带覆盖全部题目的明细，不能携带 `label`。
- 包含 `TIMEOUT` 时，服务端在 claim 前校验该 Interaction 已保存的 `autoActionType=IGNORE_QUESTIONNAIRE`
  及 `autoActionAt` 已到。旧请求不新增时间校验，不补造忽略原因。
- 超时不提交草稿答案；保留已主动忽略题目的 `USER`，其余标记 `TIMEOUT`，以整份忽略提交完整明细。
- 明细沿用现有响应、历史与留存链路，不新增数据库写入或服务端定时任务。下游及全部后端实例支持后
  再启用前端新参数；来源是客户端声明，时间校验不证明真实人工点击。

下游必须在原连接关闭后保留等待上下文，通过 session 与问卷 ID 恢复，并将后续执行关联到新的 Run-B。
续跑可继续返回现有正文、思维链、卡片、引用和结束帧；再次发问应使用新的 `approval_id`。
Run-B 复用原 user 和 assistant，追加正文和 Parts。续跑若拒答，进入已有拒答状态机与持久化 ACK 屏障，
使用发问时保存的可信输入、原逻辑 Intent 入口、专家范围及本次答案重新意图；附件仅在该拒答分支重新解析。
内部输入快照不包含 Cookie 或完整 MemoryContext，不进入公开事件、历史 Parts、分享或 Resume。

配置 `financeex.domain-agent.questionnaire-wait-timeout`
（`FINANCEEX_DOMAIN_AGENT_QUESTIONNAIRE_WAIT_TIMEOUT`，默认 `0s`）控制前端自动忽略建议时间，
与 Relay 同名策略独立。启用后返回 `autoActionAt/autoActionTimeoutMs/autoActionType=IGNORE_QUESTIONNAIRE`，
有效期限必须小于 Interaction 过期时间（默认24小时）。**没有服务端定时提交任务**；页面关闭时不自行忽略。
不支持 `ignore=true` 的下游不得开启该自动动作。

答案事件先持久化，再发起 HTTP。发送前失败时条件恢复 WAITING 和原 Binding；HTTP 提交开始后视为可能送达，
之后超时、断连或协议错误不会自动重发答案，而是取消 Interaction 及仍由该 Run 持有的 Binding。
这是请求内保护，不是跨服务 exactly-once 保证。Stop 继续使用原 DomainAgent cancel 协议，忽略不等于 Stop。
连接、并发和流式期限复用普通 DomainAgent 配置。普通非问卷调用不增加查询；FULL 问卷续跑增加一次
已有轻量消息查询用于原正文续接，不读取 Parts/附件。该续跑的 Stop partial 重放也先读取同一原正文，
避免停止时覆盖发问前内容；普通 Stop 路径不增加查询。no-store 仅保留占位正文和恢复所需问卷/答案控制事实。

### 6.5、后台异步任务

异步任务能力默认关闭。启用后，DomainAgent需要在决定关闭当前流并转入后台执行时返回一条独立帧：

```text
data: {"type":"agent.async_started","message":"任务已转入后台执行"}
```

ChatService收到该帧后结束本次DomainAgent HTTP流，但业务Run保持`RUNNING`。DomainAgent应保存请求中的
`runId`，并在任务结束后通过企业网关ACL保护的内部接口回调：

```http
POST /v1/internal/domain-agent/async-tasks/callback
```

```json
{
  "runId": "run_xyz_789",
  "status": "COMPLETED",
  "resultMode": "APPEND",
  "frames": [
    {"content": "异步任务结果"},
    {"searchList": [], "metadata": {}}
  ],
  "error": null
}
```

- `status`仅支持`COMPLETED/FAILED`。
- `frames`可省略或为空，此时保持只通知任务终态；标准化后存在业务事件时`resultMode`必须为`APPEND`或`REPLACE`。
- `frames`使用DomainAgent实时流相同的对象协议，按原顺序标准化；禁止返回`agent.async_started`、`agent.refusal`等状态机控制帧，下游完成信号由ChatService过滤并统一生成。
- 纯`message.completed/agent.async_finished`帧按无结果通知处理，即使`resultMode=REPLACE`也不修改正文或Parts；同帧携带的正文、卡片或引用仍保留为业务结果。
- `APPEND`精确追加正文并追加新Parts；`REPLACE`覆盖正文并仅删除该assistant下当前run产生的旧Parts。
- `COMPLETED/FAILED`均可携带部分结果；FAILED仍使用不超过1024个Unicode码点的文本`error`收口。
- 同一个`runId`只接受一次有效回调；stop、超时或已完成后的回调返回`accepted=false`。
- 回调早于ChatService提交`ASYNC_WAITING`时返回`409/DOMAIN_AGENT_ASYNC_NOT_READY`及
  `Retry-After: 1`；DomainAgent必须使用同一`runId`和请求体按秒重试至少15秒。
- 原始请求体默认最多5MiB；单帧最多256KiB，最多128帧、128个标准业务事件和1MiB标准事件数据；
  可选`error`仅接受文本，trim后为空则省略，超过1024个Unicode码点时安全截断。单实例默认最多并发处理4个回调，
  容量满返回429，请求体、帧或事件容量超限返回413。
- DomainAgent stop接口继续使用同一个`runId`停止后台任务。普通活动Run和异步任务等待中的Stop先置为
  `CANCELLING`，等待下游HTTP结束后再完成本次本地收尾；仅HTTP 2xx记录为下游受理成功，不解析业务响应体。
  非2xx、网络错误和超时会告警，但仍继续本地取消，不自动重试。Ask User等待态保留先取消本地Interaction、
  再后台调用Stop的原顺序。
- 活动Stop订阅被调用方取消时，不再等待下游响应或Stop超时：取消该HTTP等待，继续在后台调度本地收尾。
  下游请求取消不记为受理成功；只有取得Stop控制权后才提交取消终态，仍受原终态CAS保护。
  本地收尾受调度及数据库可用性影响，不保证即时完成，也不保证下游停止计算。
- Stop HTTP使用`financeex.domain-agent.stop-timeout`（`FINANCEEX_DOMAIN_AGENT_STOP_TIMEOUT`），未配置或空白
  在Java配置类中回退到`financeex.domain-agent.timeout`，默认120s；显式零值、负值或非法格式启动失败。
  配置中心可直接设置`financeex.domain-agent.stop-timeout=10s`，按实例启动配置生效。
  新期限不改变查询空闲/总超时和问卷等待时间，也不包含数据库收尾时间；前端、网关需预留额外时间。
  未启用DomainAgent或未配置stop-path不请求下游。2xx的停止语义由下游保证，本地取消不保证下游已停止计算。
- 有结果时ChatService按`run.async_result_started -> 业务标准事件 -> run.async_finished -> message.completed -> run终态`
  提交；无结果时保持原三事件顺序。FULL模式下Event、assistant正文、Parts和终态同事务提交；no-store只实时推送业务结果。
  数据库提交后再发布实时Event，发布失败不回滚终态，前端可通过Run Resume和历史消息恢复。
 

七、集成开发准入条件
附：联调自检清单
类型
检查项
确认主体
状态
开发
业务Agent 联调环境已部署并可独立访问
业务系统
✅
开发
已完成Agent API发布
业务系统
✅
开发
EurekaX 已完成业务Agent 接入相关参数配置
EurekaX
✅
开发
双方已完成独立的功能特性的测试验证（Mock的方式）
业务系统、EurekaX
✅
开发
双方的网络通讯OK（部分Agent部署在祥云）
业务系统、EurekaX
✅
数据
Agent 元数据（名称、ID、描述）等已提供
业务系统
✅
数据
端点 URL、鉴权方式、凭证等已提供
业务系统
✅
数据
接口文档（含错误码）已提供
业务系统
✅
数据
典型测试用例已提供
业务系统、EurekaX
✅
