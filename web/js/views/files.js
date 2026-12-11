/**
 * Вкладка «Файлы»: всё, что учитель прикрепил к заданиям.
 *
 * Список приходит с сервера: в самом дневнике «Сетевой город» вложения не
 * отдаёт, они лежат в подробностях задания. Поэтому сервер копит их в кэше
 * подробностей, а кнопка «Сканировать» догружает недостающие подробности
 * в фоне — вкладка при этом остаётся отзывчивой.
 */

import { escapeHtml, toast } from '../utils.js';
import { clearDetailsCache } from './details.js';
import * as api from '../api.js';

const SCAN_POLL_MS = 1500;

let pollTimer = null;
let busy = false;

/** Иконка по расширению файла. */
function fileIcon(name) {
  const ext = String(name || "").split(".").pop().toLowerCase();
  if (["pdf"].includes(ext)) return "📕";
  if (["doc", "docx", "rtf", "odt", "txt"].includes(ext)) return "📘";
  if (["xls", "xlsx", "csv", "ods"].includes(ext)) return "📗";
  if (["ppt", "pptx", "odp"].includes(ext)) return "📙";
  if (["jpg", "jpeg", "png", "gif", "bmp", "webp", "heic"].includes(ext)) return "🖼️";
  if (["zip", "rar", "7z"].includes(ext)) return "🗜️";
  if (["mp3", "wav", "ogg", "m4a"].includes(ext)) return "🎵";
  if (["mp4", "avi", "mov", "mkv"].includes(ext)) return "🎬";
  return "📄";
}

/** «2026-11-12» → «12.11.2026». */
function formatDate(iso) {
  const match = /^(\d{4})-(\d{2})-(\d{2})/.exec(String(iso || ""));
  if (!match) return "";
  return `${match[3]}.${match[2]}.${match[1]}`;
}

/** Идентификатор файла в адресе: /api/attachment/{guid}. */
function guidOf(file) {
  const url = String((file && file.url) || "");
  const tail = url.split("/").pop() || "";
  return tail.split("?")[0];
}

function renderStatus(data) {
  const box = document.querySelector("#files-status");
  if (!box) return;
  const scan = (data && data.scan) || {};
  const count = (data && data.count) || 0;
  const pending = (data && data.pending) || 0;

  if (scan.running) {
    const total = scan.total || 0;
    const done = scan.done || 0;
    box.textContent = scan.mode === "refresh"
      ? `Проверяем задания… ${done} из ${total}`
      : `Ищем вложения… ${done} из ${total}`;
    box.classList.remove("is-error");
    return;
  }
  if (scan.error) {
    // Сканирование оборвалось ошибкой — говорим об этом прямо.
    box.textContent = `Не удалось проверить все задания: ${scan.error}`;
    box.classList.add("is-error");
    return;
  }
  if (count) {
    box.textContent = pending
      ? `Найдено файлов: ${count}. Не проверено заданий: ${pending}`
      : `Найдено файлов: ${count}`;
    box.classList.remove("is-error");
    return;
  }
  if (pending) {
    box.textContent = `Файлы ещё не найдены. Не проверено заданий: ${pending}`;
    box.classList.remove("is-error");
    return;
  }
  box.textContent = "Файлы не найдены";
  box.classList.remove("is-error");
}

/**
 * Рисует список файлов, сгруппированных по дате.
 */
export function renderFiles(data) {
  const list = document.querySelector("#files-list");
  if (!list) return;

  renderStatus(data);

  const files = (data && data.files) || [];
  if (!files.length) {
    list.innerHTML = `<div class="empty"><strong>Файлов пока нет</strong>
      Нажмите «Сканировать», чтобы найти вложения к заданиям.</div>`;
    return;
  }

  // Группируем по дате: новые сверху.
  const groups = new Map();
  for (const file of files) {
    const key = file.date || "";
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(file);
  }

  const blocks = [];
  for (const [date, items] of groups) {
    const rows = items.map((file) => {
      const guid = guidOf(file);
      const meta = [file.subject, file.topic].filter(Boolean).join(" · ");
      return `<article class="file-row">
        <div class="file-row-main">
          <span class="file-row-icon">${fileIcon(file.name)}</span>
          <div class="file-row-text">
            <div class="file-row-name">${escapeHtml(file.name)}</div>
            ${meta ? `<div class="file-row-meta">${escapeHtml(meta)}</div>` : ""}
          </div>
        </div>
        <div class="file-row-actions">
          <button class="btn btn-outline" type="button" data-file-open="${escapeHtml(guid)}"
                  data-file-name="${escapeHtml(file.name)}">Открыть</button>
          <button class="btn" type="button" data-file-save="${escapeHtml(guid)}"
                  data-file-name="${escapeHtml(file.name)}">Сохранить</button>
        </div>
      </article>`;
    }).join("");

    blocks.push(`<section class="file-group">
      <h3 class="file-group-title">${date ? escapeHtml(formatDate(date)) : "Без даты"}</h3>
      ${rows}
    </section>`);
  }

  list.innerHTML = blocks.join("");
}

/** Загружает список файлов с сервера. */
export async function loadFiles() {
  try {
    const data = await api.getFiles();
    renderFiles(data);
    if (data && data.scan && data.scan.running) startPolling();
    return data;
  } catch (e) {
    const list = document.querySelector("#files-list");
    if (list) {
      list.innerHTML = `<div class="empty"><strong>Не удалось загрузить список</strong>${escapeHtml(e.message || "")}</div>`;
    }
    return null;
  }
}

function stopPolling() {
  if (pollTimer) {
    clearTimeout(pollTimer);
    pollTimer = null;
  }
}

function startPolling() {
  stopPolling();
  pollTimer = setTimeout(async () => {
    const data = await loadFiles();
    if (data && data.scan && data.scan.running) startPolling();
    else stopPolling();
  }, SCAN_POLL_MS);
}

/** Запускает фоновое сканирование на сервере. */
async function startScan() {
  if (busy) return;
  busy = true;
  const btn = document.querySelector("#files-scan");
  if (btn) { btn.disabled = true; btn.textContent = "Сканирую…"; }
  try {
    const result = await api.scanFiles();
    if (result && result.started) {
      toast("Сканирование запущено");
      startPolling();
    } else if (result && result.scan && result.scan.running) {
      toast("Сканирование уже идёт");
      startPolling();
    } else {
      toast("Сканировать нечего: все задания уже проверены");
    }
    await loadFiles();
  } catch (e) {
    toast(e.message || "Не удалось запустить сканирование");
  } finally {
    busy = false;
    if (btn) { btn.disabled = false; btn.textContent = "Сканировать"; }
  }
}

/**
 * Обновляет список: перепроверяем задания у учителя.
 *
 * Нужно, когда учитель изменил подробности или добавил вложение:
 * сервер перечитывает задания заново и обновляет список файлов.
 */
async function refreshFiles() {
  if (busy) return;
  busy = true;
  const btn = document.querySelector("#files-refresh");
  if (btn) { btn.disabled = true; btn.textContent = "Обновляю…"; }
  try {
    const result = await api.refreshFiles();
    // Подробности заданий обновляем тоже: иначе откроется старая версия.
    await clearDetailsCache();
    if (result && result.started) {
      toast("Проверяем задания — новые файлы появятся через минуту");
      startPolling();
    } else if (result && result.scan && result.scan.running) {
      toast("Обновление уже идёт");
      startPolling();
    } else {
      toast("Обновлять нечего");
    }
    await loadFiles();
  } catch (e) {
    toast(e.message || "Не удалось обновить список");
  } finally {
    busy = false;
    if (btn) { btn.disabled = false; btn.textContent = "Обновить"; }
  }
}

/** Сохраняет файл на диск. */
async function saveFile(guid, name) {
  if (busy) return;
  busy = true;
  try {
    const info = await api.saveFile(guid, name);
    const path = (info && info.path) || "";
    toast(path ? `Файл сохранён: ${path}` : "Файл сохранён");
  } catch (e) {
    toast(e.message || "Не удалось сохранить файл");
  } finally {
    busy = false;
  }
}

/** Открывает файл в системном браузере. */
async function openFile(guid, name) {
  if (busy) return;
  busy = true;
  try {
    const info = await api.openFile(guid, name);
    if (info && info.ok === false) toast("Не удалось открыть файл");
  } catch (e) {
    toast(e.message || "Не удалось открыть файл");
  } finally {
    busy = false;
  }
}

/** Кнопки вкладки: сканирование, обновление, открытие папки. */
export function initFiles() {
  const scanBtn = document.querySelector("#files-scan");
  if (scanBtn) scanBtn.addEventListener("click", startScan);

  const refreshBtn = document.querySelector("#files-refresh");
  if (refreshBtn) refreshBtn.addEventListener("click", refreshFiles);

  const folderBtn = document.querySelector("#files-folder");
  if (folderBtn) {
    // Папку умеет открывать только версия для компьютера.
    const isDesktop = !!window.pywebview?.api;
    folderBtn.hidden = !isDesktop;
    folderBtn.addEventListener("click", async () => {
      try {
        const info = await api.openFilesFolder();
        if (!info || info.ok === false) toast("Не удалось открыть папку");
      } catch (e) {
        toast(e.message || "Не удалось открыть папку");
      }
    });
  }

  const list = document.querySelector("#files-list");
  if (list) {
    list.addEventListener("click", (event) => {
      const openBtn = event.target.closest("[data-file-open]");
      if (openBtn) { openFile(openBtn.dataset.fileOpen, openBtn.dataset.fileName); return; }
      const saveBtn = event.target.closest("[data-file-save]");
      if (saveBtn) { saveFile(saveBtn.dataset.fileSave, saveBtn.dataset.fileName); }
    });
  }
}
