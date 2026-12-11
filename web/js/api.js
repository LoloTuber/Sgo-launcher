export async function fetchJson(url, options) {
  const res = await fetch(url, Object.assign(
    { headers: { Accept: "application/json" } }, options,
  ));
  let payload = null;
  try { payload = await res.json(); }
  catch (e) { throw new Error(`Сервер вернул не JSON (HTTP ${res.status})`); }
  if (res.status === 401) {
    // Сессия СГО не восстановилась — покажем экран входа.
    window.dispatchEvent(new CustomEvent("sgo:unauthorized"));
  }
  if (!res.ok || payload.ok === false) {
    throw new Error(payload.error || `Ошибка HTTP ${res.status}`);
  }
  return payload;
}

export const getQuick = () => fetchJson("/api/quick");

export const getGrades = (term) => {
  const url = term ? `/api/grades?term=${encodeURIComponent(term)}` : "/api/grades";
  return fetchJson(url);
};

export const getResults = (term, mode) => {
  const params = new URLSearchParams();
  if (term) params.set("term", term);
  if (mode) params.set("mode", mode);
  const qs = params.toString();
  return fetchJson(qs ? `/api/results?${qs}` : "/api/results");
};

export const getDiary = (weekIso, force) => {
  const params = [];
  if (weekIso) params.push(`week=${encodeURIComponent(weekIso)}`);
  // refresh=1 — читать неделю заново, а не отдавать предзагруженную копию.
  if (force) params.push("refresh=1");
  const url = params.length ? `/api/diary?${params.join("&")}` : "/api/diary";
  return fetchJson(url);
};

export const getSchedule = (weekIso) => {
  const url = weekIso ? `/api/schedule?week=${weekIso}` : "/api/schedule";
  return fetchJson(url);
};

/**
 * Подробности задания.
 * refresh=true — перечитать у СГО: учитель мог изменить описание
 * или добавить вложение.
 */
export const getAssignmentDetails = (id, refresh) => {
  const url = refresh
    ? `/api/assignment/${encodeURIComponent(id)}?refresh=1`
    : `/api/assignment/${encodeURIComponent(id)}`;
  return fetchJson(url);
};

/** Сведения о сборке приложения — показываются в служебном режиме. */
export const getAbout = () => fetchJson("/api/about");

/**
 * Просит сервер заранее загрузить подробности заданий.
 * Сервер отвечает сразу, а сами подробности кладёт в кэш в фоне.
 */
export const preloadDetails = (ids) => {
  const list = (ids || []).join(",");
  if (!list) return Promise.resolve(null);
  return fetchJson(`/api/assignment/preload?ids=${encodeURIComponent(list)}`);
};

/**
 * Предзагрузка соседних недель дневника (сервер делает это в фоне).
 * Сервер сам отвечает сразу, а данные кладёт в кэш.
 */
export const preloadDiary = (weeks = 2) =>
  fetchJson(`/api/diary/preload?weeks=${encodeURIComponent(weeks)}`);

export const postRefresh = () => fetch("/api/refresh", { method: "POST" }).catch(() => null);

/* --- Файлы заданий --- */

const jsonPost = (url, body) => fetchJson(url, {
  method: "POST",
  headers: { Accept: "application/json", "Content-Type": "application/json" },
  body: JSON.stringify(body || {}),
});

/** Все файлы, найденные в заданиях: имя, предмет, дата, адрес. */
export const getFiles = () => fetchJson("/api/files");

/** Фоновое сканирование: сервер догружает подробности заданий и ищет вложения. */
export const scanFiles = () => jsonPost("/api/files/scan");

/** Перепроверка заданий: ловим новые вложения и правки учителя. */
export const refreshFiles = () => jsonPost("/api/files/refresh");

/** Сохраняет файл на диск: ПК — «Загрузки\Дневник», Android — «Загрузки» телефона. */
export const saveFile = (guid, name) => jsonPost(`/api/attachment/${encodeURIComponent(guid)}/save`, { name });

/** Открывает файл в системном браузере. */
export const openFile = (guid, name) => jsonPost("/api/files/open", { guid, name });

/** Открывает папку с сохранёнными файлами (есть только на ПК). */
export const openFilesFolder = () => jsonPost("/api/files/open-folder");