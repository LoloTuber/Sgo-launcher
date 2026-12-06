/**
 * Порядок верхних вкладок.
 *
 * Вкладки можно переставлять: в настройках («Интерфейс» → «Верхняя панель»)
 * у каждой есть ручка для перетаскивания и кнопки «вверх/вниз». Перетаскивание
 * работает мышью, кнопки — и мышью, и пальцем. Порядок сохраняется в браузере
 * и применяется при следующем запуске.
 *
 * Скрытые вкладки из порядка не выбрасываются: их место сохраняется, чтобы
 * вернутая вкладка встала на прежнее место.
 */

const ORDER_KEY = "sgo.tabOrder";

/** localStorage может быть недоступен (приватный режим) — тогда просто без сохранения. */
function lsGet(key) {
  try { return localStorage.getItem(key); } catch (_) { return null; }
}

function lsSet(key, value) {
  try { localStorage.setItem(key, value); } catch (_) { /* ignore */ }
}

/** Порядок вкладок по умолчанию — как в разметке. */
export function defaultTabOrder() {
  return Array.from(document.querySelectorAll("#tabs .tab[data-tab]"))
    .map((tab) => tab.dataset.tab)
    .filter(Boolean);
}

/** Текущий порядок: сохранённый, но только с теми вкладками, что есть в разметке. */
export function getTabOrder() {
  const defaults = defaultTabOrder();
  let saved = [];
  try {
    const parsed = JSON.parse(lsGet(ORDER_KEY) || "[]");
    if (Array.isArray(parsed)) saved = parsed.filter((id) => defaults.includes(id));
  } catch (_) {
    saved = [];
  }
  // Вкладки, добавленные в новой версии приложения, встают в конец.
  for (const id of defaults) {
    if (!saved.includes(id)) saved.push(id);
  }
  return saved;
}

/** Сохраняет порядок вкладок. */
export function setTabOrder(order) {
  lsSet(ORDER_KEY, JSON.stringify(order));
}

/** Переставляет кнопки в верхней панели по сохранённому порядку. */
export function applyTabOrder() {
  const nav = document.querySelector("#tabs");
  if (!nav) return;
  const order = getTabOrder();
  const buttons = new Map(
    Array.from(nav.querySelectorAll(".tab[data-tab]")).map((btn) => [btn.dataset.tab, btn])
  );
  for (const id of order) {
    const btn = buttons.get(id);
    if (btn) nav.appendChild(btn);
  }
}

/** Переставляет строки списка вкладок в настройках. */
function applyOrderToList(order) {
  const list = document.querySelector("#tabs-order-list");
  if (!list) return;
  const rows = new Map(
    Array.from(list.querySelectorAll(".tab-order-row")).map((row) => [row.dataset.tabId, row])
  );
  for (const id of order) {
    const row = rows.get(id);
    if (row) list.appendChild(row);
  }
}

/** Обновляет состояние строк: галочки, кнопки «вверх/вниз». */
function refreshRowStates() {
  const list = document.querySelector("#tabs-order-list");
  if (!list) return;
  const rows = Array.from(list.querySelectorAll(".tab-order-row"));
  rows.forEach((row, index) => {
    const box = row.querySelector(".tab-toggle");
    row.classList.toggle("is-hidden", !!box && !box.checked);
    const up = row.querySelector('.tab-move-btn[data-move="-1"]');
    const down = row.querySelector('.tab-move-btn[data-move="1"]');
    if (up) up.disabled = index === 0;
    if (down) down.disabled = index === rows.length - 1;
  });
}

/** Сохраняет новый порядок и применяет его к панели и к списку в настройках. */
function commitOrder(order) {
  setTabOrder(order);
  applyTabOrder();
  applyOrderToList(order);
  refreshRowStates();
}

/**
 * Готовит список вкладок в настройках: ручка, название и кнопки «вверх/вниз».
 * Вызывать нужно до того, как приложение переберёт переключатели.
 */
export function initTabOrder() {
  const list = document.querySelector("#tabs-order-list");
  if (!list || list.dataset.orderReady === "1") return;
  list.dataset.orderReady = "1";

  const labels = Array.from(list.querySelectorAll(".tab-toggle"))
    .map((box) => box.closest("label"))
    .filter(Boolean);

  for (const label of labels) {
    const box = label.querySelector(".tab-toggle");
    if (!box) continue;
    const id = box.value;

    const row = document.createElement("div");
    row.className = "tab-order-row";
    row.dataset.tabId = id;
    row.draggable = true;

    const handle = document.createElement("span");
    handle.className = "tab-order-handle";
    handle.title = "Перетащите, чтобы изменить порядок";
    handle.textContent = "⋮⋮";

    const move = document.createElement("span");
    move.className = "tab-order-move";
    for (const [delta, title, glyph] of [[-1, "Поднять выше", "↑"], [1, "Опустить ниже", "↓"]]) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "tab-move-btn";
      btn.dataset.move = String(delta);
      btn.dataset.tabId = id;
      btn.title = title;
      btn.setAttribute("aria-label", title);
      btn.textContent = glyph;
      move.appendChild(btn);
    }

    label.parentNode.insertBefore(row, label);
    row.append(handle, label, move);
  }

  // Перемещение кнопками — работает и мышью, и пальцем.
  list.querySelectorAll(".tab-move-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      const order = getTabOrder();
      const from = order.indexOf(btn.dataset.tabId);
      const to = from + (Number(btn.dataset.move) < 0 ? -1 : 1);
      if (from < 0 || to < 0 || to >= order.length) return;
      order.splice(from, 1);
      order.splice(to, 0, btn.dataset.tabId);
      commitOrder(order);
    });
  });

  // Перетаскивание мышью.
  let dragId = null;
  list.querySelectorAll(".tab-order-row").forEach((row) => {
    row.addEventListener("dragstart", (event) => {
      dragId = row.dataset.tabId;
      row.classList.add("is-dragging");
      if (event.dataTransfer) {
        event.dataTransfer.effectAllowed = "move";
        try { event.dataTransfer.setData("text/plain", dragId); } catch (_) { /* ignore */ }
      }
    });
    row.addEventListener("dragend", () => {
      row.classList.remove("is-dragging");
      dragId = null;
    });
    row.addEventListener("dragover", (event) => {
      if (!dragId || dragId === row.dataset.tabId) return;
      event.preventDefault();
      row.classList.add("is-over");
    });
    row.addEventListener("dragleave", () => row.classList.remove("is-over"));
    row.addEventListener("drop", (event) => {
      event.preventDefault();
      row.classList.remove("is-over");
      const source = dragId || (event.dataTransfer ? event.dataTransfer.getData("text/plain") : "");
      const target = row.dataset.tabId;
      if (!source || !target || source === target) return;
      const order = getTabOrder();
      const from = order.indexOf(source);
      const to = order.indexOf(target);
      if (from < 0 || to < 0) return;
      order.splice(from, 1);
      order.splice(to, 0, source);
      commitOrder(order);
    });
  });

  // Скрытая вкладка — галочка снята: показываем это приглушённо.
  list.querySelectorAll(".tab-toggle").forEach((box) => {
    box.addEventListener("change", () => refreshRowStates());
  });

  commitOrder(getTabOrder());
}
