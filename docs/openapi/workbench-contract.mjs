// OpenAPI structure lives here; wire examples come exclusively from the design ledger.
import { alternativeAcks, alternatives, blocks, executorPage, live, reads, sections, tx } from './workbench-baseline.mjs';

const str = { type: 'string' }, text = { ...str, minLength: 1 };
const id = { ...text, maxLength:128, pattern:'^[A-Za-z0-9_.-]{1,128}$' };
const title = { ...text, maxLength:300 }, stepTitle = { ...text, maxLength:100 };
const integer = { type: 'integer', minimum: 0 }, bool = { type: 'boolean' };
const seq = { ...str, pattern: '^(0|[1-9][0-9]*)$' }, positive = { ...str, pattern: '^[1-9][0-9]*$' };
const date = { ...str, format: 'date-time' }, minute = { ...str, pattern: '^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]$', description: '北京时间 YYYY-MM-DDTHH:mm' };
const dict = { type: 'object', additionalProperties: true };
const obj = (properties, required = Object.keys(properties)) => ({ type: 'object', properties, ...(required.length && { required }), additionalProperties: false });
const arr = items => ({ type: 'array', items }), nonempty = items => ({ ...arr(items), minItems: 1 });
const ref = name => ({ $ref: '#/components/schemas/' + name });
const enums = (...values) => ({ ...str, enum: values });
const one = (...schemas) => ({ oneOf: schemas });
const nullable = schema => ({ ...schema, nullable: true });
const groupSummary = {...text, pattern:'\\S', maxLength:65536,
  description:'主责 Agent 提供的分组整体摘要，独立于组内步骤摘要和完成进度。上报非空摘要后，已绑定的授权私聊通过 session.card.updated 收到只读 GROUP_SUMMARY 回答；同组原位更新。'};
const named = obj({ id, name:text }), display = obj({ name:text }), creator = obj({ type: enums('PRODUCT','USER'), id, name:text });
const taskStatus = enums('PENDING','RUNNING','WAITING_HUMAN','PAUSED','FAILED','COMPLETED','TERMINATED');
const stepStatus = enums(...taskStatus.enum, 'SKIPPED');
const plan = { plannedStart: nullable(minute), plannedEnd: nullable(minute) };
const edit = { title, description: nullable({ ...str, maxLength:1000 }), statusDescription:nullable({ ...str,maxLength:8192 }),
  progressSummary: nullable({ ...str, maxLength:1000 }), status: taskStatus, executingAgents: arr(named), owner: named, participants: arr(named),
  collaboratingAgents: arr(named), recommendedSkills: arr(named), tags: arr(str), extensions: dict, taskContext: nullable(dict),
  businessCode:nullable({ ...str,maxLength:128 }), agentExecutionStatus:{...text,maxLength:128}, ...plan };
// Java String.isBlank uses Character.isWhitespace, including U+001C–001F and excluding nonbreaking spaces.
const tenantId = { ...text, maxLength:128,
  pattern:String.raw`[^\u0009-\u000d\u001c-\u0020\u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]`,
  // Some JSON parsers accept isolated UTF-16 surrogates. A high/low pair encodes one valid character.
  not:{pattern:String.raw`\u0000|[\ud800-\udbff](?![\udc00-\udfff])|(?:^|[^\ud800-\udbff])[\udc00-\udfff]`},
  description:'企业 SDK 的原始 Unicode 字符串，最多 128 个码点，非空白，不含 NUL（U+0000）或未配对的代理码元。独立建单直接传入，旧请求可使用应用的唯一登记归属。CHAT 仅接受与来源会话租户一致的值。' };
const create = { ...edit, tenantId, status: enums('PENDING'), requestId: id, locale: enums('zh','en'), appId: id, appName:{...text,maxLength:256}, creator, responsibleAgent: named };
const createRequired = 'requestId channel locale appId appName owner responsibleAgent creator title status agentExecutionStatus executingAgents'.split(' ');
const action = enums('START','PAUSE','RESUME','TERMINATE','DELETE');
const ctl = { requestId: id, expectedTaskVersion: positive };
const change = (type, data) => obj({ type: enums(type), data });
const executionDetails = { ...arr(obj({
  title:{...text,pattern:'\\S',maxLength:100}, result:{...text,pattern:'\\S',maxLength:1000}
},['title'])), maxItems:128, description:'默认在首次 RUNNING → COMPLETED 时冻结有序业务动作，所有当前任务成员可见。联调模式允许在完成时或步骤已完成后补报。' };
const trustedHttpsUrl = {...text, format:'uri', maxLength:2048, pattern:'^[Hh][Tt][Tt][Pp][Ss]://[^/@?#\\s]+(?:[/?#]|$)'};
const cardUrl = {...trustedHttpsUrl, description:'步骤人工确认项的 HTTPS 渲染地址。省略时按 cardType 渲染。授权会话在 diyCardScene.cardUrl 保留此地址；外层会话渲染入口 payload.cardUrl 只取 EX 配置。'};
const resultUrl = {...trustedHttpsUrl, description:'步骤完成时可选的业务结果页。联调模式允许补报已完成步骤的结果页。须通过服务端的可信 HTTPS 地址校验，禁止 URL 用户信息、凭据和跳转参数。'};
const completedStatus = {properties:{status:enums('COMPLETED')}};
const resultData = {...dict, description:'可选办理结果对象，与 resultSummary 独立。允许 {}，顶层不可为 null 或数组。内部字段及内容由 Agent 定义。查询已办历史时，服务端将其与完整发卡 data 合并。'};
const receipt = obj({stepId:id, waitEventId:id, cardId:id, receiptId:id, handledAt:{...date,maxLength:64}, handledBy:id,
  resultSummary:{...text,pattern:'\\S',maxLength:1000},resultData}, ['stepId','waitEventId','cardId','receiptId']);
const humanCardData = {...dict, description:'Agent 定义的人工确认卡展示对象，允许 {}。两种模式均支持自定义字段名、嵌套对象、数组和多行 Markdown 等 JSON 内容。'};
const publicHumanCardData = {...dict, description:'当前用户获准查看的人工卡原始 data。绑定会话的 diyCardScene 是完整待办单项，本字段在 diyCardScene.data。各字符串保留下游发送的换行、标点和 Markdown 文本。'};
const cardTask = {taskId:id, taskTitle:title, taskStatus, responsibleAgent:display};
const elapsedSeconds = {...integer, description:'整单从首次启动至结束或当前的累计秒数，含等待和暂停。未启动时省略。'};
const confirmationBase = {...cardTask, stepId:id, cardId:id, cardUrl, waitEventId:id, title:str, appId:id, cardType:id, createdAt:date};
const confirmationRequired = [...Object.keys(cardTask),'stepId','cardId','waitEventId','appId','cardType','createdAt','status','canHandle'];
const pendingConfirmation = obj({...confirmationBase, status:enums('PENDING'), canHandle:{type:'boolean',enum:[true]},
  data:publicHumanCardData}, [...confirmationRequired,'data']);
const readOnlyCard = {...confirmationBase, canHandle:{type:'boolean',enum:[false]},
  displayData:{...dict,description:'本轮该卡最后保存的完整发卡 data。绑定会话的 diyCardScene 为完整历史单项；已办、撤回、未确认关闭均保留 displayData 且只读。'}};
const requiredHistory = [...confirmationRequired,'displayData'];
const historyConfirmation = one(
  obj({...readOnlyCard, status:enums('HANDLED'), handledAt:date, handledBy:id, resultSummary:str,
    resultData:{...dict,description:'已办项的完整问卷及答案。服务端将发卡 data 与回执 resultData 递归合并，同名字段以回执为准，数组整体替换，显式 null 保留。空回执对象返回原问卷；未提供结果时省略本字段。'}},requiredHistory),
  obj({...readOnlyCard, status:enums('WITHDRAWN','CLOSED_UNCONFIRMED')},requiredHistory));
const stepPatch = { stepId:id, title:stepTitle, description:nullable({...str,maxLength:8192}), groupId:nullable(id), sortOrder:integer, status:stepStatus,
  executingAgents:arr(named), statusDescription:nullable({...str,maxLength:8192}), summary:nullable({...str,maxLength:65536}), executionDetails, resultUrl, ...plan };
const baseCard = { type: enums('workbench.step_card'), cardId: id };
const audience = nonempty(id);
const relaxedAudience = {nullable:true,description:'仅联调模式容忍缺失或无效名单；只保留数组中属于本任务当前成员的字符串 ID，无匹配则无人可见。'};
const strictInlineAudience = {properties:{humanConfirmations:{type:'array',items:{
  type:'object',required:['visibleUserIds'],properties:{visibleUserIds:audience}}}}};
const inlineConfirmation = obj({cardId:id, cardUrl, cardType:id, title:{...text,pattern:'\\S',maxLength:256},
  visibleUserIds:relaxedAudience, data:humanCardData}, ['cardId','cardType','data']);
const whileWaiting = {properties:{status:enums('WAITING_HUMAN')}};
const noCompletionFields = {not:{anyOf:[{required:['executionDetails']},{required:['resultUrl']}]}};
const effectiveCompletion = {anyOf:[noCompletionFields,completedStatus]};
const ordinaryProgress = {properties:{
  type:enums('task.updated','step.updated','step.upsert','group.upsert'),
  data:{not:{anyOf:[
    ...['owner','participants','executingAgents','collaboratingAgents','humanConfirmations'].map(key => ({required:[key]})),
    {required:['status'],properties:{status:enums('TERMINATED')}}
  ]}}
}};
const stateHeader = {kind:enums('STATE_CHANGE'), eventId:id, agentId:id, assignmentVersion:positive, expectedTaskVersion:positive};
const upsert = { ...baseCard, action: enums('UPSERT'), appId: id };
const humanFrame = (strict) => obj({...upsert,purpose:enums('HUMAN'),title:str,cardUrl,cardType:id,data:humanCardData,waitEventId:id,
  visibleUserIds:strict ? audience : relaxedAudience}, [...Object.keys(upsert),'purpose','cardType','data','waitEventId',...(strict ? ['visibleUserIds'] : [])]);
const publicBase = {source:enums('domain-agent'),sourceType:enums('workbench.step_card'),cardId:id,outputSeq:positive};
const publicPayload = one(ref('PublicCard'),{...dict,not:{type:'object',required:['sourceType'],properties:{sourceType:enums('workbench.step_card')}}});
const frame = one(ref('StepCard'),
  { ...dict, not: { type:'object', required:['type'], properties:{ type:enums('workbench.step_card') } } });
const batch = { kind: enums('OUTPUT_FRAMES'), agentId: id, assignmentVersion: positive, operationId: id,
  firstFrameNo: positive, frames: { ...nonempty(frame), maxItems: 128 } };
const progress = obj({ completed: integer, total: integer });
const publicTask = { taskId:id, title, status:taskStatus, owner:named, appId:id, appName:text, progress, responsibleAgent:display, createdAt:date };
const page = (key, item) => obj({ [key]:arr(item), nextCursor:nullable(str) });
const process = { operations: arr(ref('Operation')), lastOutputSeq: seq, nextCursor: nullable(str) };
const wait = { status: stepStatus, stepVersion: positive, waitEventId: nullable(str) };
const schema = {
  Create: one(obj({ ...create, channel: enums('EXTERNAL','AGENT','SCHEDULED') }, createRequired),
    { ...obj({ ...create, channel: enums('CHAT'), creator:obj({...creator.properties,type:enums('USER')}),
        sessionId:{...id,description:'来源平台会话 ID，取 ChatService 发给 Agent 的 chatSessionId。'},
        taskCreationContext:{deprecated:true,description:'兼容旧请求。提供 sessionId 时忽略此字段。'} },
        createRequired.filter(key => !['owner','creator'].includes(key))),
      anyOf:[{required:['sessionId']}, {required:['taskCreationContext'],properties:{taskCreationContext:{...text,maxLength:4096}}}] }),
  CreateAck: obj({taskId:id, status:enums('PENDING'), taskVersion:positive, assignmentVersion:positive, feedSeq:positive, referenceToken:{...text,description:'CHAT 来源任务的短期展示凭据。按会话建单时，平台须已配置签名密钥，且建单时来源会话正在执行的 Run 在返回回执时仍活跃。'}},
    ['taskId','status','taskVersion','assignmentVersion','feedSeq']),
  Change: {allOf:[ref('RelaxedChange'), {properties:{data:{...strictInlineAudience,anyOf:[noCompletionFields,{...completedStatus,required:['status']}]}}}]},
  RelaxedChange: one(change('task.updated', { ...obj(edit, []), minProperties:1 }), change('task.assigned',obj({responsibleAgent:named})),
    change('task.deleted',obj({requestId:id})),
    change('group.upsert',obj({groupId:id,title:stepTitle,sortOrder:integer,
      summary:nullable({...groupSummary,description:groupSummary.description+'省略保留原值，显式 null 清空。'})},['groupId'])),
    change('group.removed',obj({groupId:id})),
    change('step.upsert',{...obj(stepPatch,['stepId']),...effectiveCompletion}),
    change('step.updated',{...obj({...stepPatch, humanConfirmations:{...nonempty(inlineConfirmation),
      description:'本代步骤执行者在步骤进入或维持当前等待轮次时发卡。补卡可省略 status，沿用原 waitEventId。单次更新内 cardId 唯一；整个状态批内各步骤的卡片总数受 financeex.workbench.max-frames 限制（默认 128）。'}},['stepId']),
      allOf:[effectiveCompletion,{anyOf:[{not:{required:['humanConfirmations']}},whileWaiting]}]}),
    change('step.removed',obj({stepId:id})), change('step.card_handled',receipt)),
  StateBatch: {...obj({...stateHeader, changes:nonempty(ref('Change'))}), description:'默认严格模式。新批次须提供当前任务版本。'},
  RelaxedStateBatch: {...obj({...stateHeader, changes:nonempty(ref('RelaxedChange'))},
    ['kind','eventId','agentId','assignmentVersion','changes']),
    anyOf:[{required:['expectedTaskVersion']},{properties:{changes:{type:'array',items:ordinaryProgress}}}],
    description:'仅供启用 financeex.workbench.relaxed-workflow-validation 的部署。普通进度批可省略 expectedTaskVersion 或传不高于当前版本的正整数字符串。其他批次须传当前版本。每个新批次都须提供当前指派代数。'},
  StateAck: obj({ eventId:id, taskVersion:positive, assignmentVersion:positive, feedSeq:positive }),
  StepCard: one(obj({...baseCard,action:enums('REMOVE'),purpose:enums('SAAS','HUMAN')}),
    obj({...upsert,purpose:enums('SAAS'),title:str,url:{...str,format:'uri',pattern:'^https://'},visibleUserIds:audience},
      [...Object.keys(upsert),'purpose','url']),
    humanFrame(true)),
  PublicCard:one(obj({...publicBase,action:enums('REMOVE'),purpose:enums('SAAS','HUMAN')}),
    obj({...publicBase,action:enums('UPSERT'),purpose:enums('SAAS'),appId:id,url:{...str,format:'uri'},title:str},
      ['source','sourceType','cardId','action','purpose','appId','url']),
    obj({...publicBase,action:enums('UPSERT'),purpose:enums('HUMAN'),appId:id,cardUrl,cardType:id,data:publicHumanCardData,waitEventId:id,title:str},
      ['source','sourceType','cardId','action','purpose','appId','cardType','data','waitEventId'])),
  OutputBatch: one(obj({...batch,scope:enums('TASK'),frames:{...nonempty(frame.oneOf[1]),maxItems:128}}),
    obj({...batch,scope:enums('STEP'),stepId:id})),
  RelaxedStepOutputBatch: obj({...batch,scope:enums('STEP'),stepId:id,
    frames:{...nonempty({anyOf:[frame,humanFrame(false)]}),maxItems:128}}),
  OutputAck: obj({lastAcceptedFrameNo:positive,lastOutputSeq:seq,lastFeedSeq:seq},['lastAcceptedFrameNo','lastOutputSeq']),
  TaskSummary:obj({...publicTask,elapsedSeconds},Object.keys(publicTask)),
  Task:obj({...publicTask, locale:str, creator, participants:arr(named), collaboratingAgents:arr(display), executingAgents:arr(display),
    recommendedSkills:arr(display), tags:arr(str), extensions:dict, description:str, statusDescription:str, progressSummary:str,
    businessCode:str, ...plan, remainingSeconds:integer, startedAt:date, finishedAt:date, elapsedSeconds,
    taskVersion:positive, assignmentVersion:positive, feedSeq:positive,lastTaskOutputSeq:seq,
    groups:arr(obj({groupId:id,title:stepTitle,sortOrder:integer,progress,summary:groupSummary,...cardTask,
      stepId:nullable({...id,description:'组内未移除步骤按 sortOrder、stepId 升序取首项，空组为 null。'}),elapsedSeconds},
      ['groupId','title','sortOrder',...Object.keys(cardTask),'stepId'])), steps:arr(ref('Step')),
    currentStepIds:arr(id), allowedActions:arr(action), taskProcess:ref('TaskProcess')},
    [...Object.keys(publicTask),'taskVersion','assignmentVersion','feedSeq','lastTaskOutputSeq','groups','steps','currentStepIds','allowedActions']),
  Step:obj({stepId:id,groupId:nullable(id),title:stepTitle,description:nullable(str),sortOrder:integer,...wait,lastOutputSeq:seq,summary:nullable(str),
    startedAt:date,finishedAt:date,...plan,remainingSeconds:integer,statusDescription:str},
    ['stepId','title','sortOrder','status','stepVersion','lastOutputSeq']),
  Part:obj({partOrder:integer,partType:id,sourceType:id,contentText:nullable(str),title:str,status:id,channel:id,
    displayHint:id,visible:bool,payload:publicPayload}),
  Operation:obj({operationId:id,status:enums('RUNNING','COMPLETED','INTERRUPTED'),content:str,startedAt:date,
    finishedAt:nullable(date),parts:arr(ref('Part'))}, ['operationId','status','content','startedAt','parts']),
  TaskProcess:obj({scope:enums('TASK'),...process}),
  HumanConfirmations:obj({pending:arr(pendingConfirmation),history:page('items',historyConfirmation)}),
  StepProcess:obj({scope:enums('STEP'),stepId:id,...wait,summary:nullable(str),executionDetails,resultUrl,humanConfirmations:ref('HumanConfirmations'),...process},
    ['scope','stepId','status','stepVersion','summary',...Object.keys(process)]),
  PublicChange:{...obj({type:id,objectId:id,
    data:obj({groupId:nullable(id),title:text,sortOrder:integer,status:stepStatus,summary:nullable(str),waitEventId:id},[]),
    refresh:{type:'boolean',enum:[true],description:'包含未公开输入时标记；可与已投影的 data 同时出现。'},
    executorsChanged:{type:'boolean',enum:[true],description:'仅既有步骤在 upsert/updated 中执行者 ID 集合或授权代数实际变化。无名单，不由 refresh 推断。'}},['type','objectId']),
    anyOf:[{not:{required:['executorsChanged']}},{properties:{type:enums('step.updated','step.upsert')}}],
    allOf:[{anyOf:[{properties:{type:{not:enums('step.card_handled')}}},
      obj({type:enums('step.card_handled'),objectId:id,refresh:{type:'boolean',enum:[true]}})]}]},
  Event:obj({type:enums('task-event'),topicId:text,offset:positive,details:obj({event:one(
    obj({kind:enums('STATE_CHANGE'),taskVersion:positive,changes:arr(ref('PublicChange'))}),
    obj({kind:enums('TASK_OUTPUT','STEP_OUTPUT'),operationId:id,outputSeq:positive,type:id,payload:publicPayload}),
    obj({kind:enums('STEP_OUTPUT'),outputSeq:positive,refresh:{type:'boolean',enum:[true]}}))})}),
  Session:obj({taskId:id,sessionId:id,relationType:enums('PERSONAL','SOURCE')}),
  Log:obj({auditId:id,actorType:id,actorName:text,objectType:id,objectId:id,action:id,outcome:id,occurredAt:date}),
  WorkbenchAction:one(obj({action:enums('START','PAUSE','RESUME'),...ctl}),
    obj({action:enums('TERMINATE','DELETE'),...ctl,confirmationToken:{...text,writeOnly:true,pattern:'^[0-9]{1,12}\\.[A-Za-z0-9_-]{43}$',
      description:'可信界面在明确确认后经服务端签发；绑定用户、会话、任务、动作、请求号、版本及指派，5 分钟有效。'}})),
  Run:obj({sessionId:id,message:text,workbenchAction:ref('WorkbenchAction')},['sessionId','message']),
  RunAck:obj({runId:id,sessionId:id,userMessageId:id,firstSeq:integer,createdAt:date,streamTopicId:text}),
  Error:{ type:'object',properties:{code:id}, required:['code'], additionalProperties:true },
};
const examples = values => Object.fromEntries(Object.entries(values).map(([name,value])=>[name,{value}]));
const media = (schema, values) => ({ 'application/json': {schema, ...(values && { examples:examples(values) })} });
const body = (schema, values) => ({required:true,content:media(schema,values)});
const response = (description,schema,values) => ({description,content:media(schema,values)});
const examplesFor = (entries, field) => Object.fromEntries(entries.map(t => ['tx'+t.id, t[field]]));
const p = (name,schema,required=false,where='query') => ({name,in:where,required,schema});
const pagination = [p('cursor',text),p('limit',{type:'integer',minimum:1,maximum:200,default:50})];
const limit = pagination[1], task = '/v1/chat/tasks/{taskId}', paths = {};
function operation(path, method, operationId, summary, description, parameters, requestBody, responses, errors) {
  const tag = path.includes('/internal/') ? 'Agent' : '前端';
  const params = [...path.matchAll(/{(\w+)}/g)].map(m=>p(m[1],id,true,'path')).concat(parameters);
  (paths[path] ??= {})[method] = {tags:[tag],operationId,summary,description,
    'x-enterprise-authentication': tag === 'Agent' ? '企业网关负责调用方鉴权。若限定调用方可代表的应用，在网关配置允许的 appId。CHAT 建单核对来源会话与用户归属，同步时校验业务指派和版本。' :
      '复用对话 AuthContextProvider Bean 的登录身份，无须工作台专用接口，不信浏览器租户头。按当前租户和用户检查成员、会话及动作权限；固定 1111 无法区分真实用户，仅供本地调试。',
    ...(params.length && {parameters:params}), ...(requestBody && {requestBody}), responses:{...responses,...Object.fromEntries(errors.map(n=>[n,{$ref:'#/components/responses/E'+n}]))}};
}
const created = [tx[1],tx[16]], sync = tx.filter(t=>t.request.kind), createAcks = examplesFor(created,'response');
const [invisibleTask] = blocks(sections.acceptance);
const [completedWithResult, completedWithResultAck] = blocks(sections['step-result-url']);
const [waitWithCards, waitWithCardsAck, addWaitCard, addWaitCardAck] = blocks(sections['inline-human-confirmations']);
const [handledRequest, handledAck] = blocks(sections['human-card-receipt']);
const [confirmationsPage] = blocks(sections['human-confirmations']);
const [terminated, terminatedAck, deleted, deletedAck] = blocks(sections['control-report']);
operation('/v1/internal/tasks','post','createWorkbenchTask','创建任务','CHAT 建单将本轮 Agent 请求中的 chatSessionId 作为 sessionId 提交，使用来源会话的用户租户。owner 和 creator 均可省略，由来源会话用户确定。显式提交须匹配该用户，creator.type 为 USER；只填一项时复用其显示名，都不填时以用户 ID 展示。tenantId 可省略，若传入须与会话租户一致。省略 sessionId 时兼容原 Run 签发的 taskCreationContext。AGENT、EXTERNAL、SCHEDULED 直接传 tenantId。旧请求省略时按 appId 使用已有登记的唯一租户。extensions 最多 64 个键，非空时默认须登记字段。开启 financeex.workbench.relaxed-workflow-validation 后，该租户和应用无字典时原样保存扩展对象，详情可读，不建扩展索引。有字典时仍校验字段和类型并建索引。各渠道按租户、appId、requestId 去重。',[],
  body(ref('Create'),examplesFor(created,'request')),{201:response('已创建',ref('CreateAck'),createAcks),200:response('原始建单回执',ref('CreateAck'),createAcks),
    400:response('租户无效或无法解析（INVALID_TENANT_ID）、严格模式下非空扩展缺少字典（INVALID_SCHEMA_REQUIRED）或字段校验失败',ref('Error')),
    409:response('建单键或会话关联冲突，或省略 tenantId 的独立建单具有多个登记归属（APP_TENANT_AMBIGUOUS）',ref('Error'))},[403,404]);
operation('/v1/internal/tasks/{taskId}/sync','post','syncWorkbenchTask','提交一个业务批或输出批','按 taskId 锁定任务，使用已保存的租户处理状态或输出批。请求体禁止传 tenantId。原批重试返回原 ACK。新批校验业务 Agent、主责或步骤指派和 assignmentVersion。默认按 StateBatch 校验 expectedTaskVersion；仅开启服务端联调配置的部署接受 RelaxedStateBatch。task.updated 的 extensions 沿用建单校验。联调模式下，任务未绑定版本且应用无字典时只保存原值。字典发布后，下次成功写入非空扩展时绑定最新版本并建索引。已绑定的任务沿用原版本。',[],
  body(one({anyOf:[ref('StateBatch'),ref('RelaxedStateBatch')]},{anyOf:[ref('OutputBatch'),ref('RelaxedStepOutputBatch')]}),{...examplesFor(sync,'request'),...alternatives,terminated,deleted,handled:handledRequest,completedWithResult,waitWithCards,addWaitCard}),
  {200:response('已提交的批次水位',one(ref('StateAck'),ref('OutputAck')),{...examplesFor(sync,'response'),
    terminated:terminatedAck,deleted:deletedAck,handled:handledAck,completedWithResult:completedWithResultAck,waitWithCards:waitWithCardsAck,addWaitCard:addWaitCardAck,...alternativeAcks}),
    404:response('任务或引用的资源不存在。',
      obj({code:enums('TASK_RESOURCE_NOT_FOUND')}),{invisibleTask})},[400,403,409,413]);
function get(path,name,title,description,params,schema,example,errors=[400,401,404]) {
  operation(path,'get',name,title,description,params,null,{200:response('一致读',schema,{monthlyClose:example})},errors);
}
get('/v1/chat/tasks','listWorkbenchTasks','查询我的任务','在成员范围内精确筛选；默认创建时间倒序。登记的扩展字段才可查。',[
  p('relation',{...enums('ALL','OWNER','PARTICIPANT'),default:'ALL'}),p('status',taskStatus),p('appId',id),
  p('field',id),p('op',enums('filter','search','sort')),p('value',str),p('sort',id),p('direction',enums('asc','desc')),
  p('schemaVersion',id),...pagination],page('items',ref('TaskSummary')),reads.list);
get(task,'getWorkbenchTask','读取任务基线','任务 feed 和步骤水位属于不同范围。include 可在同一快照带回任务级过程。',
  [p('include',enums('taskProcess'))],ref('Task'),reads.detail);
get(task+'/process','getWorkbenchTaskProcess','任务级过程','按 startedAt、operationId 稳定分页。',pagination,ref('TaskProcess'),reads.taskProcess);
get(task+'/steps/{stepId}/process','getWorkbenchStepProcess','步骤过程与本轮等待','同一快照的授权 Parts。完成回调若有可信结果链接，在每页顶层返回 resultUrl，缺省时不返回字段。有完成明细时每页返回同一顶层 executionDetails，按序展示一次；无明细不返回字段。步骤进入待人工时，受众可在步骤订阅的 runtime.card 中收到选项；打开步骤或收到刷新通知后重读本接口。展示过程的卡片跨页按数值 outputSeq 应用 UPSERT/REMOVE。办理入口以 humanConfirmations.pending 为准。include=humanConfirmations 返回全部当前可办卡及单独分页的授权历史。confirmationCursor 和 confirmationLimit 仅在该 include 下使用。',
  [...pagination,p('include',enums('humanConfirmations')),p('confirmationCursor',text),
    p('confirmationLimit',{type:'integer',minimum:1,maximum:200,default:50})],ref('StepProcess'),reads.stepProcess);
paths[task+'/steps/{stepId}/process'].get.responses[200].content['application/json'].examples.humanConfirmations = {
  summary:'同轮两张卡，已办卡只读，待办卡可办理',value:confirmationsPage
};
paths[task+'/steps/{stepId}/process'].get.responses[200].content['application/json'].examples.completedWithResult = {
  summary:'提供了结果链接的已完成步骤',value:reads.stepProcessWithResult
};
paths[task+'/steps/{stepId}/process'].get.responses[200].content['application/json'].examples.completedWithoutStream = {
  summary:'没有流式操作也可以有业务动作明细（独立示例）',
  value:reads.completedStepProcess
};
get(task+'/events','readWorkbenchFeed','补读任务 feed','afterFeedSeq 之后的状态与 TASK 输出，不含步骤卡。',
  [p('afterFeedSeq',seq,true),limit],obj({items:arr(ref('Event')),nextAfterFeedSeq:seq,hasMore:bool}),reads.events,[400,401,404,410]);
paths[task+'/events'].get.responses[200].content['application/json'].examples.executorChange = {value:executorPage};
get(task+'/logs','readWorkbenchLogs','公开审计','不含凭据、私聊或卡片私有数据。',pagination,page('items',ref('Log')),reads.logs);
get(task+'/sessions','listWorkbenchSessions','我的任务会话','仅返回当前用户有效关联。',pagination,page('items',ref('Session')),reads.sessions);
operation(task+'/sessions','post','openWorkbenchSession','打开个人讨论','按任务、用户和 requestId 去重；新键可开新会话。',[],
  body(obj({requestId:id}),{tx08:tx[8].request}),{201:response('新会话',ref('Session'),{tx08:tx[8].response}),
    200:response('原会话',ref('Session'),{tx08:tx[8].response})},[400,401,404,409]);
const [terminate,del] = blocks(sections.confirm);
operation('/v1/chat/runs','post','createChatRun','任务私聊或受控动作','这里只描述已关联任务会话的 Runs 用法。按真实归属和当前主责路由；受理不代表任务变化。TERMINATE/DELETE 需确认凭据。',[],
  body(ref('Run'),{question:reads.question,start:tx[17].request,terminate,delete:del}),
  {200:response('Run 启动回执；firstSeq 沿用聊天协议',ref('RunAck'),{question:reads.run,start:tx[17].response})},[400,401,403,404,409,503]);
operation(task+'/events/stream','get','streamWorkbenchEvents','从同一游标续读 SSE','只订阅一个范围；STEP 必传 stepId；Last-Event-ID 优先于 afterSeq。已开流再遇缺口发 refresh-required 后断开。',
  [p('scope',enums('TASK','STEP'),true),p('stepId',id),p('afterSeq',seq),p('Last-Event-ID',seq,false,'header')],null,
  {200:{description:'同一 WS 信封；id 与 topic offset 相同',content:{'text/event-stream':{schema:str,
    example:'id: 5\nevent: task-event\ndata: '+JSON.stringify(reads.events.items[0])+'\n\n'}}}},[400,401,404,410]);
const errors={400:'格式或参数不合法',401:'缺少可信身份',403:'已识别但未获授权',404:'资源不存在或不可见',409:'幂等、状态、版本或序号冲突',
  410:'请求范围回放过期，重读快照',413:'批大小或操作配额超限',503:'当前责任 Agent 缺少技能映射'};
export const contract = {openapi:'3.0.3', info:{title:'FinanceEX 智能工作台任务目标契约',version:'1.0',
  description:'月结目标设计示例，不代表线上实现。机器写接口直接接收 JSON，用户入口沿用对话登录身份。'},tags:[{name:'Agent'},{name:'前端'}],
  'x-workbench-websocket':{path:'/v1/chat/ws',taskOffset:'feedSeq',stepOffset:'outputSeq',examples:live,
    retraction:blocks(sections.retraction)[0]},paths,
  components:{schemas:schema,responses:Object.fromEntries(Object.entries(errors).map(([n,d])=>['E'+n,response(d,ref('Error'))]))}};
