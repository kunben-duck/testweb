// The product owns the handling page. ChatService supplies visibility and the current wait round.
export function confirmationPath({ taskId, stepId }, cursor = null) {
  const query = new URLSearchParams({ include: "humanConfirmations", confirmationLimit: "20", limit: "1" });
  if (cursor) query.set("confirmationCursor", cursor);
  return `/v1/chat/tasks/${encodeURIComponent(taskId)}/steps/${encodeURIComponent(stepId)}/process?${query}`;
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
  amount: "金额", currency: "币种", prompt: "办理提示", businessCode: "业务编码"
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
      description.append(displayValue(item));
      fields.append(node("dt", fieldLabels.get(key) || key), description);
    }
    return fields;
  }
  if (value === true) return node("span", "是");
  if (value === false) return node("span", "否");
  return node("span", value == null ? "—" : String(value));
}

function renderCard(card, pending, onHandle) {
  const row = node("article", null, "list-item confirmation");
  row.append(node("strong", card.title || card.cardType || card.cardId));
  const status = pending ? "待办理" : (labels[card.status] || "只读");
  row.append(node("span", `${status} · ${card.waitEventId} / ${card.cardId}`, "item-meta"));
  const display = pending ? card.data : card.displayData;
  if (display && Object.keys(display).length) row.append(displayValue(display));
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

export function bindStepDetails(requestJson, getRoutes) {
  const byId = id => document.getElementById(id);
  const dialog = byId("stepDetails");
  const form = byId("stepLookup");
  const notice = byId("stepNotice");
  const results = byId("stepResults");
  const pendingList = byId("pendingConfirmations");
  const historyList = byId("confirmationHistory");
  const previous = byId("previousConfirmationPage");
  const next = byId("nextConfirmationPage");
  let step;
  let cursors = [null];
  let nextCursor;
  let request;
  let lastRender;
  let refreshTimer;

  function clearCards() {
    lastRender = null;
    results.hidden = true;
    nextCursor = null;
    pendingList.replaceChildren();
    historyList.replaceChildren();
  }

  function render(snapshot) {
    const confirmations = snapshot.humanConfirmations;
    if (!Array.isArray(confirmations?.pending) || !Array.isArray(confirmations.history?.items)) {
      throw new Error("当前后端未返回人工确认卡详情");
    }
    nextCursor = confirmations.history.nextCursor;
    previous.disabled = cursors.length === 1;
    next.disabled = !nextCursor;
    const fingerprint = JSON.stringify([snapshot.status, snapshot.waitEventId, confirmations, getRoutes()]);
    if (lastRender !== fingerprint) {
      const pending = confirmations.pending.map(card => {
        const url = productActionUrl(getRoutes(), step, snapshot, card);
        return renderCard(card, true, url && (() => load(card)));
      });
      const history = confirmations.history.items.map(card => renderCard(card, false));
      pendingList.replaceChildren(...(pending.length ? pending : [node("span", "当前没有待办", "item-meta")]));
      historyList.replaceChildren(...(history.length ? history : [node("span", "暂无历史记录", "item-meta")]));
      lastRender = fingerprint;
    }
    results.hidden = false;
    notice.textContent = `${step.taskId} / ${step.stepId} · ${snapshot.status} · 历史第 ${cursors.length} 页`;
  }

  async function load(selectedCard = null) {
    request?.abort();
    const controller = new AbortController();
    request = controller;
    try {
      const read = () => requestJson(confirmationPath(step, cursors.at(-1)), {
        cache: "no-store", signal: controller.signal
      });
      let snapshot;
      try {
        snapshot = await read();
      } catch (error) {
        if (controller.signal.aborted) return;
        if (error.code !== "INVALID_cursor" || cursors.length === 1) throw error;
        cursors = [null];
        clearCards();
        snapshot = await read();
      }
      if (controller.signal.aborted) return;
      render(snapshot);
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
      clearCards();
      cursors = [null];
      notice.textContent = `查询失败：${error.message}`;
    } finally {
      if (request === controller) request = null;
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
    request?.abort();
    clearCards();
    cursors = [null];
    step = null;
    notice.textContent = "";
  });
  form.onsubmit = event => {
    event.preventDefault();
    step = { taskId: form.elements.taskId.value.trim(), stepId: form.elements.stepId.value.trim() };
    cursors = [null];
    clearCards();
    notice.textContent = "正在查询…";
    load();
  };
  next.onclick = () => {
    if (!nextCursor || request) return;
    cursors.push(nextCursor);
    load();
  };
  previous.onclick = () => {
    if (cursors.length === 1 || request) return;
    cursors.pop();
    load();
  };
  window.addEventListener("focus", () => {
    if (dialog.open && step) load();
  });
}
