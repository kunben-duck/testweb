// The product owns the handling page. ChatService supplies visibility and the current wait round.
export function confirmationPath({ taskId, stepId }, confirmationCursor = null, operationCursor = null) {
  const query = new URLSearchParams({ include: "humanConfirmations", confirmationLimit: "20", limit: "20" });
  if (confirmationCursor) query.set("confirmationCursor", confirmationCursor);
  if (operationCursor) query.set("cursor", operationCursor);
  return `/v1/chat/tasks/${encodeURIComponent(taskId)}/steps/${encodeURIComponent(stepId)}/process?${query}`;
}

function httpsUrl(value) {
  if (typeof value !== "string") return null;
  // Disallow ambiguous inputs that the browser URL parser would repair or reinterpret.
  if (!/^https:\/\/[^/\\?#@\s]+(?:[/?#]|$)/i.test(value) || /[\\\s\u0000-\u001f\u007f]/u.test(value)) return null;
  if (!URL.canParse(value)) return null;
  const url = new URL(value);
  return url.hostname && !url.username && !url.password && url.port !== "0" ? url.href : null;
}

export function productActionUrl(routes, step, snapshot, card) {
  if (snapshot.status !== "WAITING_HUMAN" || !snapshot.waitEventId || card.waitEventId !== snapshot.waitEventId ||
      card.status !== "PENDING" || card.canHandle !== true) return null;
  const route = routes?.[card.appId]?.[card.cardType];
  if (typeof route !== "string" || !URL.canParse(route)) return null;
  const url = new URL(route);
  if (url.protocol !== "https:" || url.username || url.password) return null;
  for (const [key, value] of Object.entries({
    taskId: step.taskId, stepId: step.stepId, waitEventId: card.waitEventId, cardId: card.cardId
  })) url.searchParams.set(key, value);
  return url.href;
}

const labels = {
  HANDLED: "已处理", WITHDRAWN: "已撤回", CLOSED_UNCONFIRMED: "已关闭 · 办理结果未记录"
};

function node(tag, text, className) {
  const el = document.createElement(tag);
  if (text) el.textContent = text;
  if (className) el.className = className;
  return el;
}

const fieldLabels = new Map(Object.entries({
  caseRef: "业务单号", label: "名称", description: "说明", text: "内容", summary: "摘要",
  amount: "金额", currency: "币种", prompt: "办理提示", businessCode: "业务编码", options: "可选项"
}));

function displayValue(value) {
  if (Array.isArray(value)) {
    const list = node("ul");
    for (const item of value) {
      const entry = node("li");
      entry.append(displayValue(item));
      list.append(entry);
    }
    return list;
  }
  if (value && typeof value === "object") {
    const fields = node("dl", null, "confirmation-fields");
    for (const [key, item] of Object.entries(value)) {
      const description = node("dd");
      const choices = key === "options" && Array.isArray(item) && item.every(option =>
        option && typeof option.label === "string" && Object.hasOwn(option, "value") &&
        Object.keys(option).every(field => field === "label" || field === "value"));
      if (choices) {
        const list = node("ul");
        for (const option of item) list.append(node("li", option.label));
        description.append(list);
      } else {
        description.append(displayValue(item));
      }
      fields.append(node("dt", fieldLabels.get(key) || key), description);
    }
    return fields;
  }
  if (value === true) return node("span", "是");
  if (value === false) return node("span", "否");
  return node("span", value == null ? "—" : String(value));
}

async function applyCardRenderer(container, renderer, input) {
  try {
    const readOnly = input.readOnly;
    const view = await renderer(input);
    if (!(view instanceof Element)) return;
    if (readOnly) {
      // Keep the built-in historical description available to assistive technology.
      container.firstElementChild?.classList.add("visually-hidden");
      const preview = node("div");
      preview.inert = true;
      preview.append(view);
      container.append(preview);
    } else {
      container.replaceChildren(view);
    }
  } catch {
    // The built-in fields stay visible if the host cannot render this card.
  }
}

function renderCard(card, pending, onHandle, renderer) {
  const row = node("article", null, "list-item confirmation");
  row.append(node("strong", card.title || card.cardType || card.cardId));
  const status = pending ? "待办理" : (labels[card.status] || "只读");
  row.append(node("span", `${status} · ${card.waitEventId} / ${card.cardId}`, "item-meta"));
  let display = pending ? card.data : card.displayData;
  if (!pending && card.status === "HANDLED" && card.resultData != null) display = card.resultData;
  const fields = display && Object.keys(display).length ? displayValue(display) : null;
  if (typeof renderer === "function" && httpsUrl(card.cardUrl)) {
    const content = node("div");
    if (fields) content.append(fields);
    row.append(content);
    applyCardRenderer(content, renderer, { cardUrl: card.cardUrl, data: display ?? {}, readOnly: !pending });
  } else if (fields) {
    row.append(fields);
  }
  if (!pending) {
    if (card.resultSummary) row.append(node("span", card.resultSummary));
    const handled = [card.handledBy, card.handledAt && new Date(card.handledAt).toLocaleString()].filter(Boolean);
    if (handled.length) row.append(node("span", handled.join(" · "), "item-meta"));
  } else if (onHandle) {
    const button = node("button", "去办理");
    button.type = "button";
    button.onclick = onHandle;
    row.append(button);
  } else {
    row.append(node("span", "此卡未配置业务办理入口", "item-meta"));
  }
  return row;
}

function renderOperation(operation) {
  const row = node("article", null, "list-item");
  row.append(node("strong", operation.operationId));
  const times = [operation.startedAt, operation.finishedAt].filter(Boolean).map(value => new Date(value).toLocaleString());
  row.append(node("div", [operation.status, times.join(" — ")].filter(Boolean).join(" · "), "item-meta"));
  if (operation.content) row.append(node("p", operation.content, "process-text"));
  const parts = (operation.parts || []).filter(part => part.visible !== false && part.displayHint !== "hidden");
  if (parts.length) {
    const details = node("details");
    details.append(node("summary", `查看过程记录（${parts.length}）`));
    const list = node("ol");
    for (const part of parts) {
      const item = node("li", part.title || part.partType);
      if (part.contentText && part.contentText !== part.title) item.append(node("p", part.contentText, "process-text"));
      list.append(item);
    }
    details.append(list);
    row.append(details);
  }
  return row;
}

function bindPagination(name, onChange) {
  const previous = document.getElementById(`previous${name}Page`);
  const next = document.getElementById(`next${name}Page`);
  const number = document.getElementById(`${name.toLowerCase()}PageNumber`);
  let cursors = [null];
  let nextCursor;
  next.onclick = () => {
    if (nextCursor) onChange(() => cursors.push(nextCursor));
  };
  previous.onclick = () => {
    if (cursors.length > 1) onChange(() => cursors.pop());
  };
  return {
    get cursor() { return cursors.at(-1); },
    reset() { cursors = [null]; nextCursor = null; },
    render(after) {
      nextCursor = after;
      previous.disabled = cursors.length === 1;
      next.disabled = !nextCursor;
      number.textContent = `第 ${cursors.length} 页`;
    }
  };
}

export function bindStepDetails(requestJson, getRoutes, openStepFeed, renderConfirmation) {
  const byId = id => document.getElementById(id);
  const dialog = byId("stepDetails");
  const form = byId("stepLookup");
  const notice = byId("stepNotice");
  const results = byId("stepResults");
  const pendingList = byId("pendingConfirmations");
  const historyList = byId("confirmationHistory");
  const summary = byId("stepSummary");
  const actions = byId("executionDetails");
  const operations = byId("stepOperations");
  const resultCard = byId("stepResultCard");
  const resultLink = byId("stepResultLink");
  const confirmationPages = bindPagination("Confirmation", changePage);
  const operationPages = bindPagination("Operation", changePage);
  let step;
  let request;
  let lastRender;
  let refreshTimer;
  let feed;
  let refreshPending = false;
  let retryFeedAfter = 0;

  function disconnectFeed() {
    feed?.close();
    feed = null;
    refreshPending = false;
    retryFeedAfter = 0;
  }

  function invalidate() {
    if (request) refreshPending = true;
    else if (step && dialog.open) load();
  }

  function follow(snapshot) {
    if (["COMPLETED", "SKIPPED", "TERMINATED"].includes(snapshot.status)) {
      disconnectFeed();
      return;
    }
    if (feed || !openStepFeed || Date.now() < retryFeedAfter || typeof snapshot.lastOutputSeq !== "string") return;
    const params = new URLSearchParams({ scope: "STEP", stepId: step.stepId, afterSeq: snapshot.lastOutputSeq });
    try {
      feed = openStepFeed(`/v1/chat/tasks/${encodeURIComponent(step.taskId)}/events/stream?${params}`);
    } catch {
      return; // A blocked stream must not prevent the authenticated HTTP snapshot from being displayed.
    }
    const source = feed;
    // Use the feed as a change signal. The authorized snapshot also covers cards handled or revoked since this offset.
    source.addEventListener("task-event", message => {
      if (feed !== source) return;
      try {
        const event = JSON.parse(message.data).details?.event;
        if (event?.refresh || event?.type === "runtime.card") invalidate();
      } catch {
        invalidate();
      }
    });
    source.addEventListener("refresh-required", () => {
      if (feed !== source) return;
      disconnectFeed();
      invalidate();
    });
    source.onerror = () => {
      if (feed !== source) return;
      disconnectFeed();
      retryFeedAfter = Date.now() + 5000;
      invalidate(); // A broken stream can signal revocation. Recheck now, then reconnect on a later snapshot.
    };
  }

  function changePage(move) {
    if (request) return;
    move();
    load();
  }

  function clearDetails() {
    confirmationPages.reset();
    operationPages.reset();
    lastRender = null;
    results.hidden = true;
    resultCard.hidden = true;
    resultLink.replaceChildren();
    summary.textContent = "";
    actions.replaceChildren();
    operations.replaceChildren();
    pendingList.replaceChildren();
    historyList.replaceChildren();
  }

  function render(snapshot) {
    const confirmations = snapshot.humanConfirmations;
    if (!Array.isArray(confirmations?.pending) || !Array.isArray(confirmations.history?.items)) {
      throw new Error("当前后端未返回人工确认卡详情");
    }
    confirmationPages.render(confirmations.history.nextCursor);
    operationPages.render(snapshot.nextCursor);
    const fingerprint = JSON.stringify([snapshot, getRoutes()]);
    if (lastRender !== fingerprint) {
      const url = snapshot.status === "COMPLETED" && httpsUrl(snapshot.resultUrl);
      resultCard.hidden = !url;
      resultLink.replaceChildren();
      if (url) {
        const link = node("a", "查看步骤结果");
        link.href = url;
        link.target = "_blank";
        link.rel = "noopener noreferrer";
        resultLink.append(link);
      }
      summary.textContent = snapshot.summary || "暂无执行摘要";
      const details = (snapshot.executionDetails || []).map(action => {
        const item = node("li");
        item.append(node("strong", action.title));
        if (action.result) item.append(node("p", action.result, "process-text"));
        return item;
      });
      byId("executionDetailsSection").hidden = !details.length;
      actions.replaceChildren(...details);
      const rows = (snapshot.operations || []).map(renderOperation);
      operations.replaceChildren(...(rows.length ? rows : [node("span", "暂无执行操作", "item-meta")]));
      const pending = confirmations.pending.map(card => {
        const url = productActionUrl(getRoutes(), step, snapshot, card);
        return renderCard(card, true, url && (() => load(card)), renderConfirmation);
      });
      const history = confirmations.history.items.map(card => renderCard(card, false, null, renderConfirmation));
      pendingList.replaceChildren(...(pending.length ? pending : [node("span", "当前没有待办", "item-meta")]));
      historyList.replaceChildren(...(history.length ? history : [node("span", "暂无历史记录", "item-meta")]));
      lastRender = fingerprint;
    }
    results.hidden = false;
    notice.textContent = `${step.taskId} / ${step.stepId} · ${snapshot.status}`;
  }

  async function load(selectedCard = null) {
    request?.abort();
    const controller = new AbortController();
    request = controller;
    try {
      const snapshot = await readPage(controller.signal);
      if (controller.signal.aborted) return;
      render(snapshot);
      follow(snapshot);
      if (selectedCard) {
        // Re-authorize after a user click, including partial completion within the same wait round.
        const current = snapshot.humanConfirmations.pending.find(card =>
          card.cardId === selectedCard.cardId && card.waitEventId === selectedCard.waitEventId);
        const url = current && productActionUrl(getRoutes(), step, snapshot, current);
        if (url) window.location.assign(url);
        else notice.textContent = "该待办已变更，请查看最新步骤详情";
      }
    } catch (error) {
      if (controller.signal.aborted) return;
      disconnectFeed();
      clearDetails();
      notice.textContent = `查询失败：${error.message}`;
    } finally {
      if (request === controller) {
        request = null;
        if (refreshPending) {
          refreshPending = false;
          invalidate();
        }
      }
    }
  }

  async function readPage(signal) {
    const history = confirmationPages.cursor;
    const process = operationPages.cursor;
    const read = (h, p) => requestJson(confirmationPath(step, h, p), { cache: "no-store", signal });
    // The API uses the same error code for either cursor. Retain the other page if it is still valid.
    const pages = [[history, process]];
    if (history && process) pages.push([null, process], [history, null]);
    if (history || process) pages.push([null, null]);
    for (const [h, p] of pages) {
      try {
        const snapshot = await read(h, p);
        if (!signal.aborted) {
          if (history !== h) confirmationPages.reset();
          if (process !== p) operationPages.reset();
        }
        return snapshot;
      } catch (error) {
        if (signal.aborted || error.code !== "INVALID_cursor" || (!h && !p)) throw error;
      }
    }
  }

  byId("openStepDetails").onclick = () => {
    dialog.showModal();
    form.elements.taskId.focus();
    refreshTimer = window.setInterval(() => {
      if (!document.hidden && step && !request) load();
    }, 5000);
  };
  byId("closeStepDetails").onclick = () => dialog.close();
  dialog.addEventListener("close", () => {
    clearInterval(refreshTimer);
    disconnectFeed();
    request?.abort();
    clearDetails();
    step = null;
    notice.textContent = "";
  });
  form.onsubmit = event => {
    event.preventDefault();
    disconnectFeed();
    step = { taskId: form.elements.taskId.value.trim(), stepId: form.elements.stepId.value.trim() };
    clearDetails();
    notice.textContent = "正在查询…";
    load();
  };
  window.addEventListener("auth-profile-changed", () => {
    if (!dialog.open || !step) return;
    disconnectFeed();
    clearDetails();
    load();
  });
  window.addEventListener("focus", () => {
    if (dialog.open && step) load();
  });
}
