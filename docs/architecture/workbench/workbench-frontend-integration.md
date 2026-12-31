# 智能工作台前端联调手册

本手册面向 EX Web 和移动端。以“十一月月结账差复核”为例，从用户打开任务列表写到办理待办、回看结果和断线重连。所有请求、响应和推送示例都在本文内；示例 ID 和数据为联调用途，不是线上记录。路径相对于本环境的 ChatService 网关。GET 不传请求体；POST 使用 `Content-Type: application/json`。浏览器通过现有登录态访问，不在请求体、查询参数或 WS 消息里填写用户、租户或技能来获取权限。

**先分清三个数据来源：** 任务详情告诉你“进行到哪里”；步骤过程告诉你“做过什么、我现在能办什么”；私聊 Run 只告诉你“这轮对话回答了什么”。WS/SSE 用于续接变化，刷新页面仍从 HTTP 快照起步。产品已受理表单、步骤输出结束、步骤完成、整单完成是四件不同的事。

| 页面操作 | 前端调用 | 收到后做什么 |
|---|---|---|
| 进入工作台 | WS 发送 `subscribe-user-notifications`，查询 `GET /v1/chat/tasks` | 展示当前用户负责或参与的任务，收到建单通知后按当前筛选条件刷新列表 |
| 查看日程 | 复用用户级通知订阅，查询 `GET /v1/chat/calendars/{calendarId}/activities` | 收到 `activity.created` 后按 `activityId` 去重，合并刷新当前日历 |
| 打开任务 | `GET /v1/chat/tasks/{taskId}` | 展示字段、分组、步骤，保存任务订阅基线 `feedSeq` |
| 看未归属步骤的输出 | `GET /v1/chat/tasks/{taskId}/process` | 按操作展示任务级正文和 Parts，不混入某一步 |
| 展开步骤 / 读待办及已办 | `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process` | 普通执行过程常驻；需要卡片列表时加 `include=humanConfirmations` |
| 收增量 / 回补 | `WS /v1/chat/ws`；`GET /v1/chat/tasks/{taskId}/events`；`GET /v1/chat/tasks/{taskId}/events/stream` | WS 为主；HTTP events 补任务 feed；SSE 可按相同范围和游标替代 WS |
| 查看操作日志 | `GET /v1/chat/tasks/{taskId}/logs` | 展示谁在何时做了什么，不从日志恢复正文 |
| 查看或新开我的任务私聊 | `GET` 或 `POST /v1/chat/tasks/{taskId}/sessions` | 取得自己的 `sessionId`，不会打开其他参与人的聊天 |
| 追问或请求控制 | `POST /v1/chat/runs` | 用返回的 Run topic 展示回答；任务状态仍以任务通知或详情为准 |

## 1. 打开列表和任务详情

月结负责人是林会计（`u-lin`），参与人是周复核（`u-zhou`）。以下先用周的身份，只看财务应用中自己参与且在运行的任务：

`GET /v1/chat/tasks?relation=PARTICIPANT&appId=finance&status=RUNNING&limit=50` → `200`

<!-- wire: list -->
```json
{
  "items": [
    {
      "taskId": "task_0123456789abcdef0123456789abcdef",
      "title": "十一月月结账差复核",
      "status": "RUNNING",
      "owner": {
        "id": "u-lin",
        "name": "林会计"
      },
      "appId": "finance",
      "appName": "财务工作台",
      "progress": {
        "completed": 0,
        "total": 2
      },
      "responsibleAgent": {
        "name": "月结主责"
      },
      "createdAt": "2026-11-30T01:01:00Z",
      "elapsedSeconds": 240
    }
  ],
  "nextCursor": null
}
```

| 查询参数 | 使用规则 |
|---|---|
| `relation` | 可省略，默认 `ALL`；`OWNER` 只查我负责的，`PARTICIPANT` 只查我参与的 |
| `appId`、`status` | 均可省略；按稳定应用 ID 精确匹配，不按 `appName` 匹配。状态：`PENDING` 待启动、`RUNNING` 进行中、`WAITING_HUMAN` 待人工、`PAUSED` 暂停、`FAILED` 异常、`TERMINATED` 已终止、`COMPLETED` 完成；步骤另有 `SKIPPED` 跳过 |
| `limit`、`cursor` | 普通列表页大小默认 50，范围 1–200。首次不传 cursor；下一页原样带上 `nextCursor` 并做 URL 编码，为 null 即到末页。换筛选、账号或排序从头查 |
| 扩展筛选、搜索、排序 | 必须有 `appId` 且该应用已登记字段和能力。`field=currency&op=filter&value=CNY` 等价于 `filter.currency=CNY`；文本搜索可用 `search.memo=凭证`；排序如 `sort=amount&direction=desc`（`asc/desc`）。可选 `schemaVersion`。字段尚未登记时不要发，非法字段/类型返回 400 |

进入某个任务后取快照。此时核差和备款并行，核差等人工，**整单仍是 RUNNING**。

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef` → `200`

<!-- wire: detail -->
```json
{
  "taskId": "task_0123456789abcdef0123456789abcdef",
  "title": "十一月月结账差复核",
  "status": "RUNNING",
  "owner": {
    "id": "u-lin",
    "name": "林会计"
  },
  "appId": "finance",
  "appName": "财务工作台",
  "progress": {
    "completed": 0,
    "total": 2
  },
  "responsibleAgent": {
    "name": "月结主责"
  },
  "createdAt": "2026-11-30T01:01:00Z",
  "locale": "zh",
  "creator": {
    "type": "PRODUCT",
    "id": "finance",
    "name": "财务工作台"
  },
  "participants": [
    {
      "id": "u-zhou",
      "name": "周复核"
    }
  ],
  "collaboratingAgents": [
    {
      "name": "对账助手"
    }
  ],
  "executingAgents": [
    {
      "name": "月结主责"
    }
  ],
  "recommendedSkills": [],
  "tags": [],
  "extensions": {
    "currency": "CNY"
  },
  "startedAt": "2026-11-30T01:03:00Z",
  "elapsedSeconds": 240,
  "taskVersion": "3",
  "assignmentVersion": "1",
  "feedSeq": "5",
  "lastTaskOutputSeq": "2",
  "groups": [
    {
      "groupId": "g1",
      "title": "复核",
      "sortOrder": 1,
      "progress": {
        "completed": 0,
        "total": 2
      },
      "taskId": "task_0123456789abcdef0123456789abcdef",
      "stepId": "s1",
      "taskTitle": "十一月月结账差复核",
      "taskStatus": "RUNNING",
      "responsibleAgent": {
        "name": "月结主责"
      },
      "elapsedSeconds": 240
    }
  ],
  "steps": [
    {
      "stepId": "s1",
      "groupId": "g1",
      "title": "核差",
      "sortOrder": 1,
      "status": "WAITING_HUMAN",
      "waitEventId": "wait-1",
      "stepVersion": "2",
      "startedAt": "2026-11-30T01:03:00Z",
      "lastOutputSeq": "5",
      "plannedStart": "2026-11-30T09:03",
      "plannedEnd": "2026-11-30T09:59",
      "remainingSeconds": 3120
    },
    {
      "stepId": "s2",
      "groupId": "g1",
      "title": "备款",
      "sortOrder": 2,
      "status": "RUNNING",
      "stepVersion": "1",
      "startedAt": "2026-11-30T01:03:00Z",
      "lastOutputSeq": "0"
    }
  ],
  "currentStepIds": [
    "s1",
    "s2"
  ],
  "allowedActions": [],
  "plannedStart": "2026-11-30T00:00",
  "plannedEnd": "2026-11-30T23:59",
  "remainingSeconds": 53520
}
```

- 列表 `items[]` 和任务详情根对象用 `title`、`status`、`responsibleAgent.name` 展示任务名称、执行状态和主责 Agent。
- `elapsedSeconds` 是整单从首次启动到当前的累计秒数，含等待和暂停，结束后固定。任务尚未启动时列表、详情、分组和分组摘要卡都省略该字段。
- `groups[].groupId` 与 `steps[].groupId` 关联；同组按 `sortOrder` 展示，`currentStepIds` 可有多个。`progress.completed/total` 是已完成数/当前计划步数，没有计划时不要画 0/0。`plannedStart/plannedEnd` 已是北京时间精确到分钟；带 `Z` 的实际时间戳再按客户端展示时区转换。
- `allowedActions` 针对当前登录用户，不由前端按状态自行授予。可选的描述、完成时间、进度或扩展字段没有返回就不要编造。列表未返回的详情字段不是空值更新。
- 需要一致读任务元数据和无步骤过程时用 `GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef?include=taskProcess`，从 `taskProcess` 读同一快照中的过程。否则独立分页。仅看列表无需给列表中的每个任务订阅。

## 2. 展开执行过程与完成结果

**任务级历史**，示例：Agent 在规划步骤前给出的回答。

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/process?limit=50` → `200`

<!-- wire: taskProcess -->
```json
{
  "scope": "TASK",
  "operations": [
    {
      "operationId": "op-plan",
      "status": "COMPLETED",
      "content": "先核差，再登记。",
      "startedAt": "2026-11-30T01:02:00Z",
      "finishedAt": "2026-11-30T01:02:00Z",
      "parts": [
        {
          "partOrder": 1,
          "partType": "ANSWER",
          "sourceType": "message.snapshot",
          "contentText": "先核差，再登记。",
          "title": "最终回答",
          "status": "COMPLETED",
          "channel": "answer",
          "displayHint": "hidden",
          "visible": false,
          "payload": {
            "content": "先核差，再登记。",
            "serverTimestampMs": 1796000520000
          }
        }
      ]
    }
  ],
  "lastOutputSeq": "2",
  "nextCursor": null
}
```

**步骤级历史**，示例：核差步骤曾输出思考、业务卡和正文。展开步骤时先取该步快照，再订阅该步的 `lastOutputSeq` 之后的事件。

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/steps/s1/process?limit=50` → `200`

<!-- wire: stepProcess -->
```json
{
  "scope": "STEP",
  "stepId": "s1",
  "summary": null,
  "operations": [
    {
      "operationId": "op-check",
      "status": "COMPLETED",
      "content": "差额 1,200 元。",
      "startedAt": "2026-11-30T01:04:00Z",
      "finishedAt": "2026-11-30T01:06:00Z",
      "parts": [
        {
          "partOrder": 1,
          "partType": "THINKING",
          "sourceType": "think",
          "contentText": "核对两份账表",
          "title": "思考过程",
          "status": "STREAMING",
          "channel": "thinking",
          "displayHint": "collapsible",
          "visible": true,
          "payload": {
            "source": "domain-agent",
            "sourceType": "think",
            "type": "think",
            "thinkTitle": "核对两份账表",
            "serverTimestampMs": 1796000640000
          }
        },
        {
          "partOrder": 2,
          "partType": "CARD",
          "sourceType": "workbench.step_card",
          "contentText": null,
          "title": "账差明细",
          "status": "COMPLETED",
          "channel": "card",
          "displayHint": "card",
          "visible": true,
          "payload": {
            "source": "domain-agent",
            "sourceType": "workbench.step_card",
            "cardId": "case-page",
            "purpose": "SAAS",
            "action": "UPSERT",
            "appId": "finance",
            "url": "https://finance.example.invalid/cases/17",
            "outputSeq": "3"
          }
        },
        {
          "partOrder": 3,
          "partType": "CARD",
          "sourceType": "workbench.step_card",
          "contentText": null,
          "title": "在途款复核",
          "status": "COMPLETED",
          "channel": "card",
          "displayHint": "card",
          "visible": true,
          "payload": {
            "source": "domain-agent",
            "sourceType": "workbench.step_card",
            "cardId": "transit-17",
            "purpose": "HUMAN",
            "action": "UPSERT",
            "appId": "finance",
            "cardType": "transit-review",
            "data": {
              "caseRef": "case-17"
            },
            "waitEventId": "wait-1",
            "outputSeq": "4"
          }
        },
        {
          "partOrder": 4,
          "partType": "ANSWER",
          "sourceType": "message.snapshot",
          "contentText": "差额 1,200 元。",
          "title": "最终回答",
          "status": "COMPLETED",
          "channel": "answer",
          "displayHint": "hidden",
          "visible": false,
          "payload": {
            "content": "差额 1,200 元。",
            "serverTimestampMs": 1796000760000
          }
        }
      ]
    }
  ],
  "lastOutputSeq": "5",
  "nextCursor": null,
  "status": "WAITING_HUMAN",
  "stepVersion": "2",
  "waitEventId": "wait-1"
}
```

| 位置 | 展示规则 |
|---|---|
| `operations[]` | 一次操作一个 `operationId`；同一步可以有多次操作。`content` 是该操作累计正文；`parts` 按 `partOrder` 展示可见的思考、工具、引用和卡片。不要把隐藏的 `ANSWER` 正文快照与 `content` 重复渲染 |
| `scope=STEP` 的摘要 | `summary` 是步骤摘要，不是最后一个操作的正文。`message.completed` 只结束一次操作；不能由此打勾步骤或整单 |
| `purpose=SAAS` 的过程卡 | 按本步骤的 `cardId`、数值型顺序的 `outputSeq` 处理：`UPSERT` 完整替换卡，`REMOVE` 撤下它。只打开本次授权响应里有效的应用入口。不要因后一条普通正文而删卡，也不要从已失权的本地缓存恢复链接 |
| `executionDetails` 与 `resultUrl` | 完成步骤可有逐动作列表（`title` 必有，`result` 可省）和独立的结果链接。两者都不是实时流的必填字段。收到完成通知后重读**步骤过程**；缺哪个就隐藏哪个，不从摘要提取 URL |
| `cursor` / `nextCursor` | 按操作分页，不是按 Part 翻页。页内没看到某卡不代表已撤卡。换步骤重置游标；合并多页时不要让较旧的状态或水位覆盖较新的快照 |

以下是两个独立的已完成步骤响应。相同读取方式：`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/steps/s-review/process`。即使没有流式操作，前端仍能展示动作列表或打开结果页。

只有执行明细和摘要：

<!-- wire: completedStepProcess -->
```json
{
  "scope": "STEP",
  "stepId": "s-review",
  "status": "COMPLETED",
  "stepVersion": "2",
  "summary": "凭证已复核",
  "executionDetails": [
    {
      "title": "查询凭证"
    },
    {
      "title": "复核",
      "result": "账实相符"
    }
  ],
  "operations": [],
  "lastOutputSeq": "0",
  "nextCursor": null
}
```

只有结果链接和摘要：

<!-- wire: stepProcessWithResult -->
```json
{
  "scope": "STEP",
  "stepId": "s-review",
  "status": "COMPLETED",
  "stepVersion": "2",
  "summary": "凭证已复核",
  "resultUrl": "https://finance.example.invalid/reviews/J17",
  "operations": [],
  "lastOutputSeq": "0",
  "nextCursor": null
}
```

## 3. 人工处理：从收到卡到回看结果

下面用独立联调场景演示同一张 J17 卡的完整生命周期。核差步骤为 `s-check`，当前登录人林会计在该卡的可见范围内。卡由 Agent 随步骤更新带入，这类卡不要求先有操作正文，因此示例的 `operations` 可以为空。

**办理前：取当前待办。** 浏览器调用：

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/steps/s-check/process?include=humanConfirmations&confirmationLimit=20` → `200`

```json
{
  "scope": "STEP",
  "stepId": "s-check",
  "status": "WAITING_HUMAN",
  "stepVersion": "4",
  "waitEventId": "evt-step-wait",
  "summary": null,
  "operations": [],
  "lastOutputSeq": "2",
  "nextCursor": null,
  "humanConfirmations": {
    "pending": [{
      "taskId": "task_0123456789abcdef0123456789abcdef",
      "stepId": "s-check",
      "taskTitle": "十二月月结差异复核", "taskStatus": "RUNNING", "responsibleAgent": {"name": "月结主责"},
      "cardId": "transit-review-J17",
      "waitEventId": "evt-step-wait",
      "appId": "finance",
      "cardType": "transitReview",
      "cardUrl": "https://finance.example.invalid/cards/transit-review",
      "title": "核实在途款登记号",
      "status": "PENDING",
      "canHandle": true,
      "createdAt": "2026-12-31T07:20:00Z",
      "data": {
        "caseRef": "J17",
        "prompt": "请核实在途款登记号",
        "options": [
          {"value": "matched", "label": "登记号一致"},
          {"value": "need_voucher", "label": "退回补充凭证"}
        ]
      }
    }],
    "history": {"items": [], "nextCursor": null}
  }
}
```

`data` 是该卡最新的、授权用户可读的业务 JSON 对象，不是固定问卷 DTO。这里 `options[].label` 用来显示，`value` 才是财务产品识别的选项值；换一家产品不一定有 `options`。按 `appId/cardType` 选渲染器，`cardUrl` 可省略。保留换行、数组顺序和布尔值；未知卡型给出安全的只读提示，不执行自定义 HTML/脚本。用 `taskId + stepId + waitEventId + cardId` 标识一次待办；同一轮同卡刷新时替换，不新增第二张。

**用户选择“登记号一致”。** 打开最新产品办理组件，由财务产品接收 `matched`、校验登录用户和业务权限、幂等保存，再由 Agent 同步回执。ChatService 前端没有通用的“提交卡片答案”接口，不要向 `/sync`、`/actions` 或聊天问卷发这个选项。产品地址和提交字段由该产品约定。产品返回成功后可显示“已提交，等待确认”并防止双击，但不能据此造一条历史、标记步骤完成或推断其他待办也已办。

**在线收到什么？** 若 Agent 在同批既回报卡已办又恢复步骤，任务 topic 收到下面的公开通知；`objectId` 指向步骤，不是卡号。通知没有 `resultData`，也不会给任务所有成员广播答案：

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef",
  "offset": "11",
  "details": {"event": {
    "kind": "STATE_CHANGE",
    "taskVersion": "11",
    "changes": [
      {"type": "step.card_handled", "objectId": "s-check", "refresh": true},
      {"type": "step.updated", "objectId": "s-check", "data": {"status": "RUNNING"}, "refresh": true}
    ]
  }}
}
```

**办理后：重读同一个 GET。** 步骤恢复运行；这次只发生业务变化，没有新的步骤输出，`lastOutputSeq` 可以保持不变。

```json
{
  "scope": "STEP",
  "stepId": "s-check",
  "status": "RUNNING",
  "stepVersion": "5",
  "summary": null,
  "operations": [],
  "lastOutputSeq": "2",
  "nextCursor": null,
  "humanConfirmations": {
    "pending": [],
    "history": {
      "items": [{
        "taskId": "task_0123456789abcdef0123456789abcdef",
        "stepId": "s-check",
        "taskTitle": "十二月月结差异复核", "taskStatus": "RUNNING", "responsibleAgent": {"name": "月结主责"},
        "cardId": "transit-review-J17",
        "waitEventId": "evt-step-wait",
        "appId": "finance",
        "cardType": "transitReview",
        "cardUrl": "https://finance.example.invalid/cards/transit-review",
        "title": "核实在途款登记号",
        "status": "HANDLED",
        "canHandle": false,
        "createdAt": "2026-12-31T07:20:00Z",
        "displayData": {
          "caseRef": "J17",
          "prompt": "请核实在途款登记号",
          "options": [
            {"value": "matched", "label": "登记号一致"},
            {"value": "need_voucher", "label": "退回补充凭证"}
          ]
        },
        "handledBy": "u-lin",
        "handledAt": "2026-12-31T07:30:00Z",
        "resultSummary": "在途款登记号 J17 已核实",
        "resultData": {
          "caseRef": "J17",
          "prompt": "请核实在途款登记号",
          "options": [
            {"value": "matched", "label": "登记号一致"},
            {"value": "need_voucher", "label": "退回补充凭证"}
          ],
          "selectedValue": "matched",
          "selectedLabel": "登记号一致",
          "checks": [{"itemCode": "VAT", "passed": true}]
        }
      }],
      "nextCursor": null
    }
  }
}
```

| 前端读取路径 | 含义与兼容处理 |
|---|---|
| `pending[]`、`history.items[]` 各项的 `taskId` 和 `stepId` | 当前卡片所属任务和步骤，可直接定位到步骤详情 |
| 两组各项的 `taskTitle`、`taskStatus`、`responsibleAgent.name` | 当前任务的名称、执行状态和主责 Agent。原 `title` 和 `status` 属于卡片。待办和历史均不返回 `elapsedSeconds` |
| `pending[].data` | 当前卡的业务输入/展示配置，不是用户答案。仅在当前等待轮次匹配且 `canHandle=true` 时启用办理入口 |
| `history.items[].displayData` | 该轮该卡最后保存的完整发卡 `data`，包括自定义问题、选项数组、嵌套对象和原文。所有历史状态均可只读展示 |
| `history.items[].resultSummary` | Agent 提供的可选办理摘要。可以只有这一句，也可以没有；不是步骤的 `summary` |
| `history.items[].resultData` | 已办项的**完整问卷及答案**。服务端在发卡 `data` 上合入回执的字段。同名子对象递归合并，其他同名字段以回执为准，数组整体替换，显式 null 保留。回执传 `{}` 时等于原问卷，未上报时省略。只读卡面可直接渲染 `item.resultData ?? item.displayData` |
| `history.items[].status` | `HANDLED` 已收到业务回执；`WITHDRAWN` 已撤回；`CLOSED_UNCONFIRMED` 办理入口已关闭但无确认回执。后两种不要写成“办理成功”。所有历史项只读，`canHandle=false`；未提供办理人或办理时间时不推测 |

**同一步可能同时有待办和已办。** 以下为多卡场景的一整页 HTTP 响应：用户还能办理卡 B，已办卡 A 的结构化结果可展开，不能因 A 办完而关闭整个步骤。

<!-- wire: multipleCards -->
```json
{
  "scope": "STEP",
  "stepId": "s1",
  "status": "WAITING_HUMAN",
  "stepVersion": "3",
  "summary": null,
  "waitEventId": "wait-1",
  "lastOutputSeq": "4",
  "operations": [
    {
      "operationId": "op-a",
      "status": "COMPLETED",
      "content": "登记第一笔在途款",
      "startedAt": "2026-11-30T01:04:00Z",
      "finishedAt": "2026-11-30T01:05:00Z",
      "parts": []
    }
  ],
  "nextCursor": "opaque-operation-cursor",
  "humanConfirmations": {
    "pending": [
      {
        "taskId": "task_0123456789abcdef0123456789abcdef",
        "stepId": "s1",
        "taskTitle": "十一月月结账差复核",
        "taskStatus": "RUNNING",
        "responsibleAgent": {
          "name": "月结主责"
        },
        "cardId": "card-b",
        "waitEventId": "wait-1",
        "appId": "finance",
        "cardType": "transit-review",
        "title": "复核第二笔在途款",
        "status": "PENDING",
        "canHandle": true,
        "createdAt": "2026-11-30T01:06:00Z",
        "data": {
          "caseRef": "case-18"
        }
      }
    ],
    "history": {
      "items": [
        {
          "taskId": "task_0123456789abcdef0123456789abcdef",
          "stepId": "s1",
          "taskTitle": "十一月月结账差复核",
          "taskStatus": "RUNNING",
          "responsibleAgent": {
            "name": "月结主责"
          },
          "cardId": "card-a",
          "waitEventId": "wait-1",
          "appId": "finance",
          "cardType": "transit-review",
          "title": "复核第一笔在途款",
          "status": "HANDLED",
          "canHandle": false,
          "createdAt": "2026-11-30T01:04:00Z",
          "handledAt": "2026-11-30T01:09:00Z",
          "resultSummary": "登记号 J17 已核实",
          "resultData": {
            "caseRef": "case-17",
            "decision": "matched",
            "checks": [
              {
                "itemCode": "VAT",
                "passed": true
              }
            ]
          },
          "displayData": {
            "caseRef": "case-17"
          }
        }
      ],
      "nextCursor": null
    }
  }
}
```

`cursor/limit` 只翻 `operations`；`confirmationCursor/confirmationLimit` 只翻 `humanConfirmations.history.items`，二者的 nextCursor 不通用。历史默认 50 条，允许 1–200；翻历史时**继续带** `include=humanConfirmations` 和上页 `history.nextCursor`，如 `GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/steps/s1/process?include=humanConfirmations&confirmationLimit=20&confirmationCursor=ENCODED_CURSOR`（替换成真实响应游标）。`pending` 不受历史分页限制；刷新、受众或步骤变化使旧游标无效时从历史第一页重读。不加 include 不返回 `humanConfirmations`，不能据此断言任务没有待办。

### 3.1 在绑定的私聊中展示同一张待办

工作台步骤页仍使用原来的步骤接口和订阅。聊天窗口通过 `/v1/chat/ws` 订阅用户通知，不创建或订阅新 Run：

```json
{"id":"watch-cards","type":"subscribe-user-notifications"}
```

以下用同一张计税卡片说明一次待办从收到到办理的过程。已绑定且有权限的用户收到独立的 assistant 消息。`content` 为空、`runId` 为 null，仍须展示 `channel=answer` 的可见卡片。下文 `scene` 表示 `parts[].payload.diyCardScene`。实时通知和会话历史都从 `scene.taskId`、`scene.stepId` 读取所属任务和步骤，与 `scene.cardId` 同级。同级的 `taskTitle`、`taskStatus`、`responsibleAgent.name` 来自当前任务。人工卡所有状态都不附带 `elapsedSeconds`。

**① 首次推送：待处理。** 读取 `notification.data.message`。`scene` 是工作台 `humanConfirmations.pending[]` 的完整单项，业务字段在 `scene.data`，不再平铺。

```json
{
  "type": "notification",
  "notification": {
    "type": "session.card.updated",
    "data": {
      "sessionId": "session_zhou",
      "messageId": "msg_tax_001",
      "message": {
        "sessionId": "session_zhou",
        "messageId": "msg_tax_001",
        "role": "assistant",
        "content": "",
        "runId": null,
        "createdAt": "2026-12-25T10:05:02Z",
        "parentMessageId": "msg_prev",
        "channel": "PC",
        "nodeOrder": 12,
        "treeDepth": 5,
        "siblingIndex": 0,
        "parts": [
          {
            "partId": "part_tax_001",
            "messageId": "msg_tax_001",
            "partOrder": 1,
            "createdAt": "2026-12-25T10:05:02Z",
            "partType": "CARD",
            "sourceType": "diyCardScene",
            "title": "请确认深圳分公司计税结果",
            "status": "INFO",
            "channel": "answer",
            "visible": true,
            "displayHint": "inline",
            "payload": {
              "source": "domain-agent",
              "sourceType": "diyCardScene",
              "cardType": "diyCardScene",
              "cardSources": [
                "diyCardScene"
              ],
              "cardUrl": "https://example.com/configured-card/index.js",
              "workbenchStatus": "PENDING",
              "canHandle": true,
              "diyCardScene": {
                "taskId": "task_0123456789abcdef0123456789abcdef",
                "stepId": "s-tax-001",
                "taskTitle": "深圳分公司十二月计税", "taskStatus": "RUNNING", "responsibleAgent": {"name": "计税助手"},
                "cardId": "card_001",
                "waitEventId": "evt_wait_001",
                "appId": "tax",
                "cardType": "TAX_CONFIRM",
                "cardUrl": "https://example.com/tax-card/index.js",
                "title": "请确认深圳分公司计税结果",
                "createdAt": "2026-12-25T10:05:00Z",
                "status": "PENDING",
                "canHandle": true,
                "data": {
                  "companyName": "深圳分公司",
                  "taxAmount": 12800,
                  "taxPeriod": "2026-12",
                  "status": "PENDING",
                  "buttons": [
                    "确认",
                    "退回"
                  ]
                }
              }
            }
          }
        ]
      }
    }
  }
}
```

**② 办理前刷新。** `GET /v1/chat/sessions/session_zhou/messages?limit=50` 从 `items[]` 取消息（两份历史示例只列目标消息，省略可选的反馈及版本信息）。消息和 Part 的时间是会话投递时间，`scene.createdAt` 是工作台的发卡时间。

```json
{
  "items": [
    {
      "sessionId": "session_zhou",
      "messageId": "msg_tax_001",
      "role": "assistant",
      "content": "",
      "runId": null,
      "createdAt": "2026-12-25T10:05:02Z",
      "parentMessageId": "msg_prev",
      "channel": "PC",
      "nodeOrder": 12,
      "treeDepth": 5,
      "siblingIndex": 0,
      "parts": [
        {
          "partId": "part_tax_001",
          "messageId": "msg_tax_001",
          "partOrder": 1,
          "createdAt": "2026-12-25T10:05:02Z",
          "partType": "CARD",
          "sourceType": "diyCardScene",
          "title": "请确认深圳分公司计税结果",
          "status": "INFO",
          "channel": "answer",
          "visible": true,
          "displayHint": "inline",
          "payload": {
            "source": "domain-agent",
            "sourceType": "diyCardScene",
            "cardType": "diyCardScene",
            "cardSources": [
              "diyCardScene"
            ],
            "cardUrl": "https://example.com/configured-card/index.js",
            "workbenchStatus": "PENDING",
            "canHandle": true,
            "diyCardScene": {
              "taskId": "task_0123456789abcdef0123456789abcdef",
              "stepId": "s-tax-001",
              "taskTitle": "深圳分公司十二月计税", "taskStatus": "RUNNING", "responsibleAgent": {"name": "计税助手"},
              "cardId": "card_001",
              "waitEventId": "evt_wait_001",
              "appId": "tax",
              "cardType": "TAX_CONFIRM",
              "cardUrl": "https://example.com/tax-card/index.js",
              "title": "请确认深圳分公司计税结果",
              "createdAt": "2026-12-25T10:05:00Z",
              "status": "PENDING",
              "canHandle": true,
              "data": {
                "companyName": "深圳分公司",
                "taxAmount": 12800,
                "taxPeriod": "2026-12",
                "status": "PENDING",
                "buttons": [
                  "确认",
                  "退回"
                ]
              }
            }
          },
          "runId": null,
          "contentText": null
        }
      ],
      "tokenCount": null,
      "assistantSource": null,
      "originType": "NORMAL",
      "locked": false,
      "sourceSessionId": null,
      "sourceMessageId": null,
      "editedFromMessageId": null,
      "regeneratedFromMessageId": null,
      "metadataJson": null,
      "attachments": []
    }
  ],
  "nextCursor": null
}
```

**③ 办理后推送：更新原回答。** 卡片通过业务产品办理，不向 ChatService 提交答案。假设 Agent 成功回报办理人、时间、摘要和 `resultData={"status":"COMPLETED","buttons":[],"approved":true,"confirmUser":"张三"}`。`scene` 变为工作台 `humanConfirmations.history.items[]` 的完整单项，`displayData` 保留发卡数据，`resultData` 已含合并后的完整结果。

```json
{
  "type": "notification",
  "notification": {
    "type": "session.card.updated",
    "data": {
      "sessionId": "session_zhou",
      "messageId": "msg_tax_001",
      "message": {
        "sessionId": "session_zhou",
        "messageId": "msg_tax_001",
        "role": "assistant",
        "content": "",
        "runId": null,
        "createdAt": "2026-12-25T10:05:02Z",
        "parentMessageId": "msg_prev",
        "channel": "PC",
        "nodeOrder": 12,
        "treeDepth": 5,
        "siblingIndex": 0,
        "parts": [
          {
            "partId": "part_tax_001",
            "messageId": "msg_tax_001",
            "partOrder": 1,
            "createdAt": "2026-12-25T10:05:02Z",
            "partType": "CARD",
            "sourceType": "diyCardScene",
            "title": "请确认深圳分公司计税结果",
            "status": "INFO",
            "channel": "answer",
            "visible": true,
            "displayHint": "inline",
            "payload": {
              "source": "domain-agent",
              "sourceType": "diyCardScene",
              "cardType": "diyCardScene",
              "cardSources": [
                "diyCardScene"
              ],
              "cardUrl": "https://example.com/configured-card/index.js",
              "workbenchStatus": "HANDLED",
              "canHandle": false,
              "resultSummary": "深圳分公司计税结果已确认",
              "diyCardScene": {
                "taskId": "task_0123456789abcdef0123456789abcdef",
                "stepId": "s-tax-001",
                "taskTitle": "深圳分公司十二月计税", "taskStatus": "RUNNING", "responsibleAgent": {"name": "计税助手"},
                "cardId": "card_001",
                "waitEventId": "evt_wait_001",
                "appId": "tax",
                "cardType": "TAX_CONFIRM",
                "cardUrl": "https://example.com/tax-card/index.js",
                "title": "请确认深圳分公司计税结果",
                "createdAt": "2026-12-25T10:05:00Z",
                "status": "HANDLED",
                "canHandle": false,
                "handledBy": "00859938",
                "handledAt": "2026-12-25T10:30:00Z",
                "resultSummary": "深圳分公司计税结果已确认",
                "displayData": {
                  "companyName": "深圳分公司",
                  "taxAmount": 12800,
                  "taxPeriod": "2026-12",
                  "status": "PENDING",
                  "buttons": [
                    "确认",
                    "退回"
                  ]
                },
                "resultData": {
                  "companyName": "深圳分公司",
                  "taxAmount": 12800,
                  "taxPeriod": "2026-12",
                  "status": "COMPLETED",
                  "buttons": [],
                  "approved": true,
                  "confirmUser": "张三"
                }
              }
            }
          }
        ]
      }
    }
  }
}
```

**④ 办理后刷新。** 再次请求同一历史接口，`messageId`、`partId` 和创建时间不变。已有旧版关联消息读取时也返回新结构，无需依赖旧卡面或等待补推。

```json
{
  "items": [
    {
      "sessionId": "session_zhou",
      "messageId": "msg_tax_001",
      "role": "assistant",
      "content": "",
      "runId": null,
      "createdAt": "2026-12-25T10:05:02Z",
      "parentMessageId": "msg_prev",
      "channel": "PC",
      "nodeOrder": 12,
      "treeDepth": 5,
      "siblingIndex": 0,
      "parts": [
        {
          "partId": "part_tax_001",
          "messageId": "msg_tax_001",
          "partOrder": 1,
          "createdAt": "2026-12-25T10:05:02Z",
          "partType": "CARD",
          "sourceType": "diyCardScene",
          "title": "请确认深圳分公司计税结果",
          "status": "INFO",
          "channel": "answer",
          "visible": true,
          "displayHint": "inline",
          "payload": {
            "source": "domain-agent",
            "sourceType": "diyCardScene",
            "cardType": "diyCardScene",
            "cardSources": [
              "diyCardScene"
            ],
            "cardUrl": "https://example.com/configured-card/index.js",
            "workbenchStatus": "HANDLED",
            "canHandle": false,
            "resultSummary": "深圳分公司计税结果已确认",
            "diyCardScene": {
              "taskId": "task_0123456789abcdef0123456789abcdef",
              "stepId": "s-tax-001",
              "taskTitle": "深圳分公司十二月计税", "taskStatus": "RUNNING", "responsibleAgent": {"name": "计税助手"},
              "cardId": "card_001",
              "waitEventId": "evt_wait_001",
              "appId": "tax",
              "cardType": "TAX_CONFIRM",
              "cardUrl": "https://example.com/tax-card/index.js",
              "title": "请确认深圳分公司计税结果",
              "createdAt": "2026-12-25T10:05:00Z",
              "status": "HANDLED",
              "canHandle": false,
              "handledBy": "00859938",
              "handledAt": "2026-12-25T10:30:00Z",
              "resultSummary": "深圳分公司计税结果已确认",
              "displayData": {
                "companyName": "深圳分公司",
                "taxAmount": 12800,
                "taxPeriod": "2026-12",
                "status": "PENDING",
                "buttons": [
                  "确认",
                  "退回"
                ]
              },
              "resultData": {
                "companyName": "深圳分公司",
                "taxAmount": 12800,
                "taxPeriod": "2026-12",
                "status": "COMPLETED",
                "buttons": [],
                "approved": true,
                "confirmUser": "张三"
              }
            }
          },
          "runId": null,
          "contentText": null
        }
      ],
      "tokenCount": null,
      "assistantSource": null,
      "originType": "NORMAL",
      "locked": false,
      "sourceSessionId": null,
      "sourceMessageId": null,
      "editedFromMessageId": null,
      "regeneratedFromMessageId": null,
      "metadataJson": null,
      "attachments": []
    }
  ],
  "nextCursor": null
}
```

**消费与恢复规则**

1. 按 `sessionId + messageId` 定位。首次收到的回答在当前路径末尾展示；已有回答按原位置和 `partId` 更新，不追加、不切换历史分支。私聊有正在运行的对话或待回答的聊天问卷时，新增回答等会话空闲后再投递。新等待轮次的同名卡是新回答。
2. 只有 `payload.workbenchStatus=PENDING` 且 `payload.canHandle=true` 才允许办理。Part 的 `status=INFO` 是展示提示。已办项只读展示 `scene.resultData ?? scene.displayData`；同名子对象已递归合并，数组整体替换，显式 null 保留。回执传 `{}` 时结果等于原卡，省略结果时仅有 `displayData`。撤回（`WITHDRAWN`）或等待结束未确认（`CLOSED_UNCONFIRMED`）保留授权的 `displayData`，只读展示真实状态，不能视为已办理。
3. 撤权可能收到 `{"type":"notification","notification":{"type":"session.card.updated","data":{"sessionId":"session_zhou","messageId":"msg_tax_001","unavailable":true}}}`。立即清除旧卡面和入口，历史中不可见的 Part 也不渲染。分享、分支副本和运营代查不取得私人表单。
4. 若通知只有两个 ID，调用 `GET /v1/chat/sessions/session_zhou/messages?leafMessageId=msg_tax_001&limit=1` 补读。断线或重新打开会话时按 `GET /v1/chat/sessions/session_zhou/messages?limit=50` 正常加载当前路径。以授权后的历史为准，不依赖通知补发或 Run Resume。
5. 四种状态的会话渲染入口均只看 `payload.cardUrl`，未配置有效地址则省略。`scene.cardUrl` 是步骤卡的可选地址，`scene.cardType` 是业务类型，不得用它们覆盖外层会话配置。普通对话卡片保持原格式。

### 3.2 分组整体摘要

从 `GET /v1/chat/tasks/{taskId}` 的 `groups[].summary` 读取主责 Agent 上报的摘要。它与 `steps[].summary`、任务的 `progressSummary` 相互独立，不参与进度计算。举例，正常计税分组的详情对象为：

```json
{"taskId":"task_0123456789abcdef0123456789abcdef","stepId":"s-tax-001","taskTitle":"深圳分公司十二月计税","taskStatus":"RUNNING","responsibleAgent":{"name":"计税助手"},"elapsedSeconds":2100,"groupId":"tax-normal","title":"正常计税","sortOrder":3,"progress":{"completed":6,"total":6},"summary":"正常计税完成：6 个作业全部成功"}
```

只订阅任务 topic 就能收到分组变化。仅更新摘要时，任务事件示例：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"181","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"135","changes":[{"type":"group.upsert","objectId":"tax-normal","data":{"groupId":"tax-normal","summary":"正常计税完成：6 个作业全部成功"}}]}}}
```

完整详情未返回摘要表示该组暂无摘要。增量事件按分组 ID 合并：`summary` 为字符串时整体替换，显式 `null` 时清空，字段缺失则保留当前摘要。断线补读和 SSE 使用相同规则。

**绑定会话另外收到一条只读回答。** 任务 topic 用于刷新工作台；聊天区订阅用户通知并消费 `session.card.updated`。不要把上面的任务事件再插入聊天区。以下是同一次更新对应的会话通知：

```json
{
  "type": "notification",
  "notification": {
    "type": "session.card.updated",
    "data": {
      "sessionId": "session_zhou",
      "messageId": "msg_tax_summary",
      "message": {
        "sessionId": "session_zhou", "messageId": "msg_tax_summary",
        "role": "assistant", "runId": null, "content": "",
        "createdAt": "2026-12-25T10:38:36Z", "parentMessageId": "msg_previous", "channel": "PC",
        "nodeOrder": 13, "treeDepth": 6, "siblingIndex": 0,
        "parts": [{
          "partId": "part_tax_summary", "messageId": "msg_tax_summary", "partOrder": 1,
          "createdAt": "2026-12-25T10:38:36Z", "partType": "CARD", "channel": "answer",
          "sourceType": "diyCardScene", "title": "正常计税", "visible": true,
          "displayHint": "inline", "status": "INFO",
          "payload": {
            "source": "domain-agent", "sourceType": "diyCardScene", "cardType": "diyCardScene",
            "cardSources": ["diyCardScene"], "canHandle": false,
            "cardUrl": "https://finance.example.invalid/cards/workbench.js",
            "diyCardScene": {
              "type": "GROUP_SUMMARY", "taskId": "task_0123456789abcdef0123456789abcdef",
              "taskTitle": "深圳分公司十二月计税", "taskStatus": "RUNNING", "responsibleAgent": {"name": "计税助手"}, "elapsedSeconds": 2100,
              "stepId": "s-tax-001", "groupId": "tax-normal", "title": "正常计税", "summary": "正常计税完成：6 个作业全部成功"
            }
          }
        }]
      }
    }
  }
}
```

按 `payload.diyCardScene.type=GROUP_SUMMARY` 识别，展示分组标题和摘要。与任务详情的 `groups[]` 一样，使用 `taskTitle`、`taskStatus`、`responsibleAgent.name` 和可选的 `elapsedSeconds` 展示整单信息。`taskId` 指向所属任务，`stepId` 指向该组当前未移除的第一个步骤，按 `sortOrder` 升序排列，同序时按 `stepId` 升序。空组仍展示摘要，`stepId` 为 `null` 时不提供步骤跳转。它不是人工待办，不返回 `workbenchStatus`，不显示办理按钮。可选的 `payload.cardUrl` 来自服务端统一配置。只有上报摘要时已绑定且当前有权限的私聊才会收到；没有会话不会自动新建。

同一会话同一分组只保留一条消息。任务标题、状态或主责变更时，已有分组摘要与人工卡会刷新。会话历史按当前任务信息展示。仅累计时间增长不触发推送。以 `sessionId + messageId` 插入或替换，改名或修订不改变消息位置。清空摘要、移除分组或失权时收到 `unavailable=true` 则移除展示。只有 ID 或重连时使用会话历史补读，未返回可见 Part 则清除旧卡，不用 Run Resume。

## 4. 在线看变化，断线后接着看

**游标按用途收存。** 前端以登录用户和完整 topic 分开保存十进制字符串，不转 JS `Number` 丢精度（需比较时用 `BigInt`，不要按字典序比较）。

| 名称 | 取自哪里 | 用在哪里 |
|---|---|---|
| `feedSeq` | 任务详情快照/任务 topic 信封 `offset` | `task:{taskId}` 的续订位置，业务变化和不归属步骤的输出共用它 |
| `lastOutputSeq` | 步骤过程快照；同一步所有操作共用 | `task:{taskId}:step:{stepId}` 的续订位置；**不用任务详情的 feedSeq 当步骤游标** |
| `lastTaskOutputSeq` | 任务详情，或任务级过程的 `lastOutputSeq` | 表示任务级展示输出的水位，不是任务 topic 的续订位置 |
| `taskVersion` / `stepVersion` | 任务/步骤的业务快照 | 判断状态快照和控制请求版本；输出增量不一定改变业务版本 |
| `assignmentVersion` | 当前主责指派版本 | 标识责任交接，不用来分页或订阅；原始输入 `frameNo` 是 Agent 内部协议，前端不用 |
| Run `sequence` / `firstSeq` | 私聊 Run 启动和输出 | 只恢复自己的对话，不与任一工作台游标互换 |

**建立连接。** 在已有登录态下打开 `/v1/chat/ws`，同一物理连接可承载多个订阅。没有必要为每一步新建连接。

前端发送：
```json
{"id":"connect-wb","type":"connect","presence":"foreground"}
```

收到：
```json
{"id":"connect-wb","type":"reply","reply":{"type":"connect","connectionId":"conn-example","presence":"foreground"}}
```

**任务列表发现新任务。** 在同一连接上订阅用户级通知，此时无需知道 `taskId`。每条连接只需订阅一次。

```json
{"id":"sub-wb-user","type":"subscribe-user-notifications"}
```

首次建单事务提交后，服务向任务所属租户的负责人和初始参与人各发布一条实时提示，同一用户兼具两种身份时只发布一次。幂等重试只返回原建单回执。

聊天建单（`channel=CHAT`）时，负责该任务的创建用户还会收到 `data.sessionId`，可用它关联发起建单的平台会话。

```json
{"type":"notification","notification":{"type":"task.created","data":{"taskId":"task_0123456789abcdef0123456789abcdef","sessionId":"session_source_example"}}}
```

其他初始参与人的消息只含 `taskId`。非聊天渠道建单时，所有接收人也只收到 `taskId`。

```json
{"type":"notification","notification":{"type":"task.created","data":{"taskId":"task_0123456789abcdef0123456789abcdef"}}}
```

收到提示后按当前筛选条件重新查询 `GET /v1/chat/tasks`。此提示只实时投递，重连后重新订阅，在收到订阅确认时查询列表，补齐离线期间创建的任务。

**日程登记成功。** 复用上面的 `subscribe-user-notifications` 订阅。整批登记首次提交后，服务对每条日程分别通知安排人和该条 `participant` 中的参与人。同一日程对同一用户只发一次，事务回滚和幂等重放均不推送。

匹配到登记对话时，安排人收到的 `sessionId` 可用于定位发起登记的平台会话。日程到点后会另建会话。

```json
{"type":"notification","notification":{"type":"activity.created","data":{"activityId":"act_example","sessionId":"session_source_example"}}}
```

其他参与人以及未匹配到来源会话的安排人只收到日程 ID。

```json
{"type":"notification","notification":{"type":"activity.created","data":{"activityId":"act_example"}}}
```

按 `activityId` 去重，同一会话可以创建多条日程。收到提示或重连订阅成功后，使用当前选中的 `calendarId` 刷新日程列表。收到 `activity.created` 时仅更新日程，后续收到 `task.created` 再刷新任务列表。

**任务订阅。** 以下从月结刚创建时的快照 `feedSeq="1"` 回放；若实际读到的是等待阶段的 `"5"`，应直接从 `"5"` 开始。`afterSeq` 不含该条；`reply` 只确认订阅，不是数据。

客户端订阅：
<!-- wire: ws0 -->
```json
{
  "id": "sub-main",
  "type": "subscribe",
  "topicId": "task:task_0123456789abcdef0123456789abcdef",
  "afterSeq": "1"
}
```

服务端确认：
<!-- wire: ws1 -->
```json
{
  "id": "sub-main",
  "type": "reply",
  "reply": {
    "type": "subscribe",
    "topicId": "task:task_0123456789abcdef0123456789abcdef"
  }
}
```

随后连续收到 F2、F3、F4。前两条是无步骤的正文与输出结束；第三条才是新增分组和两个步骤的业务变化：
<!-- wire: ws2 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef",
  "offset": "2",
  "details": {
    "event": {
      "kind": "TASK_OUTPUT",
      "operationId": "op-plan",
      "outputSeq": "1",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "先核差，再登记。"
      }
    }
  }
}
```

<!-- wire: ws3 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef",
  "offset": "3",
  "details": {
    "event": {
      "kind": "TASK_OUTPUT",
      "operationId": "op-plan",
      "outputSeq": "2",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  }
}
```

<!-- wire: ws4 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef",
  "offset": "4",
  "details": {
    "event": {
      "kind": "STATE_CHANGE",
      "taskVersion": "2",
      "changes": [
        {
          "type": "task.updated",
          "objectId": "task_0123456789abcdef0123456789abcdef",
          "data": {
            "status": "RUNNING"
          },
          "refresh": true
        },
        {
          "type": "group.upsert",
          "objectId": "g1",
          "data": {
            "groupId": "g1",
            "title": "复核",
            "sortOrder": 1
          }
        },
        {
          "type": "step.upsert",
          "objectId": "s1",
          "data": {
            "groupId": "g1",
            "title": "核差",
            "sortOrder": 1,
            "status": "RUNNING"
          },
          "refresh": true
        },
        {
          "type": "step.upsert",
          "objectId": "s2",
          "data": {
            "groupId": "g1",
            "title": "备款",
            "sortOrder": 2,
            "status": "RUNNING"
          },
          "refresh": true
        }
      ]
    }
  }
}
```

**步骤订阅。** 建立 s1 时该步快照为 0；步骤已开始有输出则用实际快照值。
<!-- wire: ws5 -->
```json
{
  "id": "sub-step",
  "type": "subscribe",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "afterSeq": "0"
}
```

<!-- wire: ws6 -->
```json
{
  "id": "sub-step",
  "type": "reply",
  "reply": {
    "type": "subscribe",
    "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1"
  }
}
```

下面是周复核获准看见的 s1 完整展示序列（每块是一帧）。S1–S5 来自第一次操作，S6–S7 是办理后继续执行的新操作；换操作不重置步骤游标。按 `operationId` 分段、`message.delta` 追加正文、`message.snapshot` 替换该操作正文。`runtime.thinking/tool/progress/card/reference/agent` 按类型展示；`message.completed` 不结束步骤。

<!-- wire: step1 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "1",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "1",
      "type": "runtime.thinking",
      "payload": {
        "source": "domain-agent",
        "sourceType": "think",
        "type": "think",
        "thinkTitle": "核对两份账表"
      }
    }
  }
}
```

<!-- wire: step2 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "2",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "2",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "差额 1,200 元。"
      }
    }
  }
}
```

<!-- wire: step3 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "3",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "3",
      "type": "runtime.card",
      "payload": {
        "source": "domain-agent",
        "sourceType": "workbench.step_card",
        "cardId": "case-page",
        "purpose": "SAAS",
        "action": "UPSERT",
        "appId": "finance",
        "url": "https://finance.example.invalid/cases/17"
      }
    }
  }
}
```

<!-- wire: step4 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "4",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "4",
      "type": "runtime.card",
      "payload": {
        "source": "domain-agent",
        "sourceType": "workbench.step_card",
        "cardId": "transit-17",
        "purpose": "HUMAN",
        "action": "UPSERT",
        "appId": "finance",
        "cardType": "transit-review",
        "data": {
          "caseRef": "case-17"
        },
        "waitEventId": "wait-1"
      }
    }
  }
}
```

<!-- wire: step5 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "5",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "5",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  }
}
```

<!-- wire: step6 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "6",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-post",
      "outputSeq": "6",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "已登记在途款 J17。"
      }
    }
  }
}
```

<!-- wire: step7 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "7",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-post",
      "outputSeq": "7",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  }
}
```

**卡片与状态可能先后到达。** 任务 topic 只通知步骤已进入等待，不展示步骤卡内容；步骤 topic 的授权 `runtime.card` 才携带业务数据。先到卡时暂存，先到状态时只画“待人工”，读到同轮可办卡再启用按钮。卡撤回例（替代情形，不是上述序列之后又来一条 S5）：

<!-- wire: retraction -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "5",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "5",
      "type": "runtime.card",
      "payload": {
        "source": "domain-agent",
        "sourceType": "workbench.step_card",
        "cardId": "case-page",
        "purpose": "SAAS",
        "action": "REMOVE",
        "outputSeq": "5"
      }
    }
  }
}
```

有任务访问权但无该卡权限时，同一个 S4 位置只收到下面这帧。不要从其他成员、本地旧卡或私聊恢复业务内容。先禁用并清旧卡，再读取授权快照；整份任务撤权时直接停止订阅、清缓存。

<!-- wire: ws9 -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "4",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "outputSeq": "4",
      "refresh": true
    }
  }
}
```

既有步骤的 `executorsChanged:true` 表示执行授权已变，应立即禁用旧入口；`refresh:true` 只表示通知不完整，不能据此猜成员、执行人或卡内容。快照重建时，若需合并多页 Parts，使用同一范围和水位；分页中状态或水位变化则重读，不用过期 HTTP 响应覆盖已应用的新数据。收起步骤只退订，不会停止后台执行：

<!-- wire: ws8 -->
```json
{
  "id": "unsub-step",
  "type": "unsubscribe",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1"
}
```

```json
{"id":"unsub-step","type":"reply","reply":{"type":"unsubscribe","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1"}}
```

## 5. 刷新、断线、切设备

有本地基线且只缺任务通知时，可有限补读。例如已应用 F4：

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/events?afterFeedSeq=4&limit=50` → `200`

<!-- wire: events -->
```json
{
  "items": [
    {
      "type": "task-event",
      "topicId": "task:task_0123456789abcdef0123456789abcdef",
      "offset": "5",
      "details": {
        "event": {
          "kind": "STATE_CHANGE",
          "taskVersion": "3",
          "changes": [
            {
              "type": "step.updated",
              "objectId": "s1",
              "data": {
                "status": "WAITING_HUMAN",
                "waitEventId": "wait-1"
              }
            }
          ]
        }
      }
    }
  ],
  "nextAfterFeedSeq": "5",
  "hasMore": false
}
```

若 `hasMore=true`，把 `nextAfterFeedSeq` 原样放到下一请求的 `afterFeedSeq`；只应用本 topic 中尚未应用的帧。此接口包含任务级输出，不返回步骤流。另一页示例为既有步骤更换执行人：`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/events?afterFeedSeq=7&limit=1`。

<!-- wire: executorChange -->
```json
{
  "items": [
    {
      "type": "task-event",
      "topicId": "task:task_0123456789abcdef0123456789abcdef",
      "offset": "8",
      "details": {
        "event": {
          "kind": "STATE_CHANGE",
          "taskVersion": "6",
          "changes": [
            {
              "type": "step.updated",
              "objectId": "s2",
              "refresh": true,
              "executorsChanged": true
            },
            {
              "type": "task.updated",
              "objectId": "task_0123456789abcdef0123456789abcdef",
              "refresh": true
            }
          ]
        }
      }
    }
  ],
  "nextAfterFeedSeq": "8",
  "hasMore": false
}
```

**WS 不可用时用 SSE。** 先停止同一 topic 的旧消费者，带登录态发起以下请求。这里延续已应用 F4 的客户端；若已用 HTTP 补至 F5，就从 5 开始。首次用 `afterSeq`，重连时 `Last-Event-ID` 优先。

```http
GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/events/stream?scope=TASK&afterSeq=4 HTTP/1.1
Accept: text/event-stream
```

`200 text/event-stream`，一条完整事件：

```text
id: 5
event: task-event
data: {"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"5","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"3","changes":[{"type":"step.updated","objectId":"s1","data":{"status":"WAITING_HUMAN","waitEventId":"wait-1"}}]}}}

```

只恢复核差步骤则用 `GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/events/stream?scope=STEP&stepId=s1&afterSeq=1`。`scope=TASK` 不带 `stepId`；`scope=STEP` 必须带。下一条的 `id` 为该步骤的 2，即使另一条任务流已经到 5。SSE 的 `data` 与 WS 的业务信封一致；保活注释不是业务数据。SSR/客户端解析 SSE 时按空行切分事件，不能把每个网络 chunk 当作完整 JSON。

**恢复算法：**
1. 首次进入或换设备没有已渲染快照：重新获取任务快照；若已展开步骤，再取该步过程快照；分别订阅各自水位之后的数据。单有游标而没有状态，不能从游标凭空重建页面。
2. 短暂断开：仅在事件应用成功后推进并保存该 topic 的 offset。重复不重复追加；发现缺口停止追加，从最后连续应用的水位补。不从“当前最大 offset”直接跳过。重取快照时丢弃旧订阅晚到的响应。
3. WS 恢复时关闭同一范围的 SSE，从 SSE 最后成功应用的游标续订。限流或网络故障退避重连，不并发开同一条恢复流。

初次订阅被拒的实际信封形状：
```json
{"id":"sub-step","type":"error","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","code":"TASK_SUBSCRIBE_REJECTED","message":"Task subscription unavailable"}
```

缺少连续回放或消费过慢时，不能继续套用本地增量：
```json
{"id":"sub-step","type":"error","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","code":"TASK_REFRESH_REQUIRED","message":"Task subscription unavailable"}
```

HTTP 建流前游标过期可返回 `410`；已发 `200` 的 SSE 不能改变状态码，步骤的控制事件如下。停止旧订阅，重新读 s1 的授权 `process`（人工页加 include）并用新 `lastOutputSeq` 续接；任务范围则重读任务详情用 `feedSeq` 续接。被拒或失去成员资格时先重新验证身份和 HTTP 访问权限，不换 SSE 绕过校验。

```text
event: refresh-required
data: {"code":"TASK_REFRESH_REQUIRED","scope":"STEP","stepId":"s1"}

```

## 6. 个人会话、追问与控制

**创建自己的会话。** `POST /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/sessions`，请求体只传非空 `requestId`（最多 128 字符）：

<!-- wire: open -->
```json
{
  "requestId": "open-zhou-1"
}
```

首次 `201`，同用户、同任务、同键重发 `200`，均返回以下关联。网络超时重用原键，只有用户明确要另开私聊时才换键。

<!-- wire: session -->
```json
{
  "sessionId": "session_00000000000000000000000000000031",
  "taskId": "task_0123456789abcdef0123456789abcdef",
  "relationType": "PERSONAL"
}
```

**查我的关联会话。** `GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/sessions?limit=50` → `200`。`PERSONAL` 是个人开启的会话；`SOURCE` 是从对话建单的来源会话，两者都不是所有成员共享的群聊。

<!-- wire: sessions -->
```json
{
  "items": [
    {
      "sessionId": "session_00000000000000000000000000000031",
      "taskId": "task_0123456789abcdef0123456789abcdef",
      "relationType": "PERSONAL"
    }
  ],
  "nextCursor": null
}
```

**普通追问。** `POST /v1/chat/runs`；提供关联的 `sessionId` 即可。服务端按当前责任 Agent 选技能，前端不传目标技能。私聊正文和附件不广播到任务 topic。

<!-- wire: question -->
```json
{
  "sessionId": "session_00000000000000000000000000000031",
  "message": "为什么核差步骤要人工确认？"
}
```

`200` 回执：
<!-- wire: run -->
```json
{
  "runId": "run_00000000000000000000000000000041",
  "sessionId": "session_00000000000000000000000000000031",
  "userMessageId": "msg_user_00000000000000000000000000000041",
  "firstSeq": 12001,
  "createdAt": "2026-11-30T01:08:10Z",
  "streamTopicId": "chat-run-run_00000000000000000000000000000041"
}
```

用返回的 `streamTopicId` 订阅，首次可从 `firstSeq` 起步：
```json
{"id":"sub-private","type":"subscribe","topicId":"chat-run-run_00000000000000000000000000000041","afterSeq":12001}
```

Run 流不是 `task-event`，它推 `type=message` 的对话信封。下面是一次正文增量的示例；读 `payload.payload.encodedItem.data`，按 `sessionId + sequence` 去重，再追加 `data.payload.delta`。

```json
{
  "type":"message",
  "topicId":"chat-run-run_00000000000000000000000000000041",
  "offset":"12002",
  "payload":{"type":"conversation-turn-stream","payload":{
    "type":"stream-item","conversationId":"session_00000000000000000000000000000031",
    "turnId":"run_00000000000000000000000000000041","streamItemId":"evt_12002",
    "serverTimestampMs":1796000891000,"encodedItem":{"encoding":"chat-event-json-v1","event":"message.delta",
      "data":{"runId":"run_00000000000000000000000000000041","sessionId":"session_00000000000000000000000000000031",
        "sequence":12002,"type":"message.delta","payload":{"sourceType":"domain-agent-content","delta":"有一笔在途款需要核实。"}}}
  }}
}
```

该轮在其他设备上仍在输出时，先 `GET /v1/chat/sessions/{sessionId}/messages` 读个人历史，再 `GET /v1/chat/sessions/{sessionId}/stream-status` 确认活动 Run。无本地位置时用 `activeRunFirstSeq - 1`，已有同轮状态则用最后应用的 Run 序号。例：`GET /v1/chat/runs/run_00000000000000000000000000000041/events/resume?afterSeq=12002`，接受 `text/event-stream`，将对话数据交给同一渲染器。恢复期间不再同时订阅该 Run。`POST /v1/chat/runs/{runId}/stop`（无请求体）仅停止本轮聊天，不暂停或终止整单。

若从普通对话建单，原对话经核验可收到 `runtime.card`，其公开 payload 如下。用返回的 `taskId` 读任务详情；不再新建任务，也不保存或索取建单凭据。

```json
{"source":"domain-agent","sourceType":"task.reference","cardType":"task.reference","taskId":"task_0123456789abcdef0123456789abcdee"}
```

**负责人控制。** 以下为不同状态下的独立示例，不能向同一状态的任务依次重放。仍调用 `POST /v1/chat/runs`；每次用新的业务 `requestId` 标识一次用户决策，网络重试沿用同键同内容，`expectedTaskVersion` 取当前详情（字符串）。不在前端直调 Agent，不因回执成功直接改状态。

| 详情状态 | 责任人可请求的动作 |
|---|---|
| `PENDING` | `START`、`TERMINATE` |
| `RUNNING` | `PAUSE`、`TERMINATE` |
| `PAUSED` | `RESUME`、`TERMINATE` |
| `WAITING_HUMAN`、`FAILED` | `TERMINATE` |
| `COMPLETED`、`TERMINATED` | `DELETE` |

启动来源会话的任务，请求及 `200` 回执（其他动作也返回 Run 准入结构）：

<!-- wire: start -->
```json
{
  "sessionId": "session_00000000000000000000000000000051",
  "message": "请启动月结复核。",
  "workbenchAction": {
    "action": "START",
    "requestId": "ctl-chat-01",
    "expectedTaskVersion": "1"
  }
}
```

<!-- wire: started -->
```json
{
  "runId": "run_00000000000000000000000000000052",
  "sessionId": "session_00000000000000000000000000000051",
  "userMessageId": "msg_user_00000000000000000000000000000052",
  "firstSeq": 12002,
  "createdAt": "2026-11-30T02:01:00Z",
  "streamTopicId": "chat-run-run_00000000000000000000000000000052"
}
```

暂停与恢复分别在对应状态、读到示例版本时才可发：

```json
{"sessionId":"session_owner_close","message":"请暂停月结复核。","workbenchAction":{"action":"PAUSE","requestId":"ctl-pause-01","expectedTaskVersion":"3"}}
```

```json
{"sessionId":"session_owner_close","message":"请恢复月结复核。","workbenchAction":{"action":"RESUME","requestId":"ctl-resume-01","expectedTaskVersion":"4"}}
```

终止与删除还要求可信确认界面取得与此次操作绑定的短期 `confirmationToken`（5 分钟）。无公开签发 URL；未接入签发流程则不启用这两个动作，不能用 `approved=true` 或自由文本替代。以下签名仅示意，不能用于调用：

<!-- wire: terminate -->
```json
{
  "sessionId": "session_owner_close",
  "message": "确认终止本任务",
  "workbenchAction": {
    "action": "TERMINATE",
    "requestId": "ctl-stop-01",
    "expectedTaskVersion": "3",
    "confirmationToken": "1796001120.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
  }
}
```

<!-- wire: delete -->
```json
{
  "sessionId": "session_owner_close",
  "message": "确认删除已完成任务",
  "workbenchAction": {
    "action": "DELETE",
    "requestId": "ctl-delete-01",
    "expectedTaskVersion": "8",
    "confirmationToken": "1796001600.BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA"
  }
}
```

## 7. 任务结束、操作日志和联调验收

回到十一月月结主线：核差已经完成。收到 F9 时只把备款步骤更新为完成。此时两个步骤均已完成，但不能把顶部任务状态改成“已完成”：

<!-- wire: lastStepCompleted -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef",
  "offset": "9",
  "details": {
    "event": {
      "kind": "STATE_CHANGE",
      "taskVersion": "7",
      "changes": [
        {
          "type": "step.updated",
          "objectId": "s2",
          "data": {
            "status": "COMPLETED",
            "summary": "备款核对完成。"
          }
        }
      ]
    }
  }
}
```

收到 F10 才有整单完成的事实。这里 `refresh:true`，重取 `GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef` 获取最终状态、进度和当前用户可用动作；需要步骤结果则分别读取步骤过程。月结主线最终业务版本是 8，任务订阅水位是 10，核差步骤订阅水位是 7，三者不相互覆盖。

<!-- wire: taskCompleted -->
```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef",
  "offset": "10",
  "details": {
    "event": {
      "kind": "STATE_CHANGE",
      "taskVersion": "8",
      "changes": [
        {
          "type": "task.updated",
          "objectId": "task_0123456789abcdef0123456789abcdef",
          "data": {
            "status": "COMPLETED"
          },
          "refresh": true
        }
      ]
    }
  }
}
```

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/logs?limit=50` → `200`。`items` 是倒序公开审计记录，按 `nextCursor` 翻页，不是卡片答案、聊天记录或步骤增量。不要把某个 `outcome` 当作整单状态。

<!-- wire: logs -->
```json
{
  "items": [
    {
      "auditId": "audit_007",
      "actorType": "AGENT",
      "actorName": "月结主责",
      "objectType": "TASK",
      "objectId": "task_0123456789abcdef0123456789abcdef",
      "action": "APPLY_CHANGES",
      "outcome": "APPLIED",
      "occurredAt": "2026-11-30T01:07:00Z"
    }
  ],
  "nextCursor": "opaque-log-page-2"
}
```

| 遇到的现象 | 前端如何处置 |
|---|---|
| HTTP 400 参数或游标不合法 / WS `INVALID_TASK_CURSOR` | 检查枚举、include、分页组合。HTTP 游标原样回传；工作台 WS 的 afterSeq 传非负十进制**字符串**，不要传 JSON 数字。分页条件变了就舍弃旧游标 |
| 401 未登录；403 不允许的操作；404 `TASK_RESOURCE_NOT_FOUND` | 401 恢复登录；403 不重试写操作；跨租户、非成员、记录不存在等均可能表现为不可见，404 时清理该任务或步骤的旧数据 |
| 控制请求 409 版本冲突 / 503 技能未映射 | 重读任务并让用户重新决策，不用新版本静默重放旧命令。未配置目标技能时提示暂不可调用，读任务不需要因此停用 |
| 卡片没出现，或办理后还在等待 | 先读步骤 `status/waitEventId` 和 `include=humanConfirmations`。不在受众、不在本轮、被撤回或已办都可能不在 pending；另一张卡仍可待办。产品提交成功但 Agent 未报回执时不造历史 |
| 看到了“已办”但没有结构化结果 | 先确认读取的是授权历史的 `HANDLED` 条目，而非 WS 或 `displayData`；回执可以省略结构化答案，有读取权限的用户可从 `displayData` 查看当时的完整问卷 |
| 已收 `message.completed` 或所有步骤已完成，整单仍运行 | 渲染实际状态。只有 Agent 同步整单完成后才把整单展示为已完成；不要用计数、按钮点击或流关闭代替 |

**建议联调顺序**：周复核进入列表并展开 s1，验证任务仍运行、s1 等人工、s2 并行；用获授权账号办理 J17，比较办理前后两次 GET，再用无卡权限的成员确认看不到选项和结果；在步骤输出到一半断开 WS，改用同游标 SSE 再切回，确认正文无丢失或重复；最后在个人会话追问并停止本轮，确认任务状态不被聊天操作改写。
