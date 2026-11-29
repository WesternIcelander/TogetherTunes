// Changing the profile picture (docs/ui.md#profile-pictures): Settings → Account's "Profile picture"
// section, and the crop modal. A picked file (anything the browser decodes as an <img>; a GIF's first
// frame) opens the modal: the whole image scaled to fit, a square frame on it (drag inside to move,
// drag a corner to resize, arrows / Shift+arrows on the focused frame), the outside dimmed, and a live
// circular preview. Save draws the square into a canvas (the browser has applied any EXIF
// orientation by then) at up to 512 px and uploads it as PNG (`PUT /api/me/avatar`, or
// `PUT /api/admin/users/{id}/avatar` from Admin → Users, through the same avatarControls); the server
// makes the stored 256×256 JPEG. The maths is in avatarcrop.ts.
import { api } from "./api.js";
import { avatarChanged, avatarElement } from "./avatar.js";
import {
  clampCrop, cropText, fitScale, hitTest, initialCrop, keyCrop, moveCrop, resizeCorner, toDisplay, toSource, uploadSize,
  type Corner, type Crop,
} from "./avatarcrop.js";
import { h } from "./dom.js";
import { confirmModal, holdModal } from "./modal.js";
import { message, renderNav, type MeUser } from "./session.js";

/** The square's handles' grab distance (display px): bigger for fingers. */
const GRAB_MOUSE = 12;
const GRAB_TOUCH = 24;
/** Room around the image (display px) so the corner handles at its edges stay whole. */
const PAD = 12;

/** Decodes a picked file into an <img> (rejects when the browser can't). */
function decode(file: Blob): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const url = URL.createObjectURL(file);
    const img = new Image();
    img.onload = () => {
      if (img.naturalWidth > 0 && img.naturalHeight > 0) resolve(img);
      else reject(new Error("That file isn't a picture this browser can show."));
    };
    img.onerror = () => {
      URL.revokeObjectURL(url);
      reject(new Error("That file isn't a picture this browser can show."));
    };
    img.src = url;
  });
}

/** The chosen square of `img` as a PNG of `uploadSize` pixels. */
function cropToPng(img: HTMLImageElement, c: Crop): Promise<Blob> {
  const size = uploadSize(c);
  const canvas = document.createElement("canvas");
  canvas.width = size;
  canvas.height = size;
  const ctx = canvas.getContext("2d");
  if (ctx === null) return Promise.reject(new Error("This browser can't crop pictures."));
  ctx.imageSmoothingEnabled = true;
  ctx.imageSmoothingQuality = "high";
  ctx.drawImage(img, c.x, c.y, c.size, c.size, 0, 0, size, size);
  return new Promise((resolve, reject) => {
    canvas.toBlob((b) => {
      if (b === null) reject(new Error("The picture couldn't be made."));
      else resolve(b);
    }, "image/png");
  });
}

/**
 * Shows the crop modal for `img`. Resolves with the chosen square, or null when cancelled (Cancel,
 * Escape). `save` runs on Save (an error is shown in the modal, which stays open).
 */
function cropModal(img: HTMLImageElement, save: (c: Crop) => Promise<void>): Promise<Crop | null> {
  return new Promise((resolve) => {
    const iw = img.naturalWidth;
    const ih = img.naturalHeight;
    let crop = initialCrop(iw, ih);
    let scale = 1;

    const shown = h("img", { class: "crop-image", alt: "", draggable: "false" });
    shown.src = img.src;
    const handles = (["nw", "ne", "sw", "se"] as Corner[]).map((c) =>
      h("span", { class: "crop-handle crop-handle-" + c, "data-corner": c, "aria-hidden": "true" }));
    const frame = h("div", {
      class: "crop-frame", tabindex: "0", role: "slider",
      "aria-label": "Picture area: arrow keys move it, Shift with arrow keys resizes it",
      "aria-valuemin": String(Math.min(32, iw, ih)), "aria-valuemax": String(Math.min(iw, ih)),
    }, ...handles);
    const stage = h("div", { class: "crop-stage" }, shown, frame);
    const preview = h("canvas", { class: "crop-preview", width: "96", height: "96", "aria-hidden": "true" });
    const error = h("p", { class: "error modal-error", role: "alert" });
    const cancel = h("button", { type: "button", text: "Cancel" });
    const ok = h("button", { type: "submit", text: "Save" });
    const box = h("form", { class: "form modal-box crop-box", role: "dialog", "aria-modal": "true",
      "aria-labelledby": "crop-title" },
    h("h2", { id: "crop-title", class: "modal-title", text: "Profile picture" }),
    h("p", { class: "modal-message muted small", text: "Drag the square to choose the part to show; drag a corner to resize it." }),
    h("div", { class: "crop-layout" }, stage, h("div", { class: "crop-preview-wrap" }, preview,
      h("span", { class: "muted small", text: "Preview" }))),
    error,
    h("div", { class: "modal-buttons" }, cancel, ok));
    box.noValidate = true;
    const backdrop = h("div", { class: "modal-backdrop" }, box);

    const draw = (): void => {
      const d = toDisplay(crop, scale);
      frame.style.left = PAD + d.left + "px";
      frame.style.top = PAD + d.top + "px";
      frame.style.width = d.size + "px";
      frame.style.height = d.size + "px";
      frame.setAttribute("aria-valuenow", String(crop.size));
      frame.setAttribute("aria-valuetext", cropText(crop, iw, ih));
      const ctx = preview.getContext("2d");
      if (ctx !== null) {
        ctx.clearRect(0, 0, preview.width, preview.height);
        ctx.imageSmoothingEnabled = true;
        ctx.drawImage(img, crop.x, crop.y, crop.size, crop.size, 0, 0, preview.width, preview.height);
      }
    };
    const layout = (): void => {
      // The whole image fits the box's width and about half the window's height.
      const width = Math.max(120, (stage.parentElement?.clientWidth ?? 300) - 2 * PAD
        - (window.innerWidth >= 560 ? 112 : 0));
      const height = Math.max(120, Math.min(420, window.innerHeight * 0.5));
      scale = fitScale(iw, ih, Math.min(width, 420), height);
      shown.style.width = iw * scale + "px";
      shown.style.height = ih * scale + "px";
      stage.style.width = iw * scale + 2 * PAD + "px";
      stage.style.height = ih * scale + 2 * PAD + "px";
      draw();
    };

    // Dragging: pointer events (mouse, pen and touch; Safari has them since 13).
    let drag: { id: number; what: Corner | "move"; x: number; y: number; start: Crop } | undefined;
    stage.addEventListener("pointerdown", (ev) => {
      if (drag !== undefined || (ev.pointerType === "mouse" && ev.button !== 0)) return;
      const r = stage.getBoundingClientRect();
      const grab = ev.pointerType === "touch" ? GRAB_TOUCH : GRAB_MOUSE;
      const corner = (ev.target as Element).closest?.("[data-corner]")?.getAttribute("data-corner") as Corner | null;
      const what = corner ?? hitTest(crop, scale, ev.clientX - r.left - PAD, ev.clientY - r.top - PAD, grab);
      if (what === undefined) return;
      ev.preventDefault();
      drag = { id: ev.pointerId, what, x: ev.clientX, y: ev.clientY, start: crop };
      frame.focus({ preventScroll: true });
      try {
        stage.setPointerCapture(ev.pointerId);
      } catch {
        // not capturable (already released)
      }
      stage.classList.add("dragging");
    });
    stage.addEventListener("pointermove", (ev) => {
      if (drag === undefined || ev.pointerId !== drag.id) return;
      ev.preventDefault();
      const dx = toSource(ev.clientX - drag.x, scale);
      const dy = toSource(ev.clientY - drag.y, scale);
      crop = drag.what === "move" ? moveCrop(drag.start, dx, dy, iw, ih)
        : resizeCorner(drag.start, drag.what, dx, dy, iw, ih);
      draw();
    });
    const end = (ev: PointerEvent): void => {
      if (drag === undefined || ev.pointerId !== drag.id) return;
      drag = undefined;
      stage.classList.remove("dragging");
    };
    stage.addEventListener("pointerup", end);
    stage.addEventListener("pointercancel", end);
    frame.addEventListener("keydown", (ev) => {
      const next = keyCrop(crop, ev.key, ev.shiftKey, iw, ih);
      if (next === undefined) return;
      ev.preventDefault();
      crop = next;
      draw();
    });

    let release: (() => void) | undefined;
    let finished = false;
    const done = (v: Crop | null): void => {
      if (finished) return;
      finished = true;
      window.removeEventListener("resize", layout);
      release?.();
      resolve(v);
    };
    cancel.addEventListener("click", () => done(null));
    box.addEventListener("submit", (ev) => {
      ev.preventDefault();
      if (ok.disabled) return;
      ok.disabled = true;
      cancel.disabled = true;
      error.textContent = "";
      const chosen = clampCrop(crop, iw, ih);
      save(chosen).then(() => done(chosen), (e: unknown) => {
        error.textContent = message(e);
      }).finally(() => {
        ok.disabled = false;
        cancel.disabled = false;
      });
    });
    release = holdModal(backdrop, box, { onCancel: () => { if (!ok.disabled) done(null); }, focus: frame });
    window.addEventListener("resize", layout);
    layout();
  });
}

/** What {@link avatarControls} changes: whose picture, where it goes, and who is told. */
export interface AvatarTarget {
  userId: string;
  /** The name shown for the user (its letter shows without a picture). */
  name: string;
  /** The current picture, when there is one. */
  avatarUrl?: string;
  /** `PUT` (the cropped square as PNG) and `DELETE` go here: `/api/me/avatar` or the admin route. */
  path: string;
  /** The Remove picture confirm's question. */
  removeQuestion: string;
  /** After a saved change (the new URL) or a removal (`undefined`). */
  changed: (avatarUrl: string | undefined) => void;
  signal: AbortSignal;
}

/**
 * The profile picture controls, shared by Settings → Account and Admin → Users: the current picture in
 * a circle, **Change picture…** (the file picker, then the crop modal; Save uploads to `target.path`)
 * and, with a picture, **Remove picture** (a destructive confirm, then `DELETE target.path`), with their
 * status and error lines.
 */
export function avatarControls(target: AvatarTarget): HTMLElement {
  let avatarUrl = target.avatarUrl;
  const signal = target.signal;
  const current = h("div", { class: "avatar-current" });
  const input = h("input", { type: "file", accept: "image/*", hidden: true, tabindex: "-1", "aria-hidden": "true" });
  const change = h("button", { type: "button", text: "Change picture…" });
  const remove = h("button", { type: "button", text: "Remove picture" });
  const status = h("p", { class: "muted small", role: "status" });
  const error = h("p", { class: "error", role: "alert" });
  const show = (): void => {
    current.replaceChildren(avatarElement({ kind: "user", id: target.userId, name: target.name, avatarUrl }, "avatar-large"));
    remove.hidden = avatarUrl === undefined;
  };
  const changed = (url: string | undefined): void => {
    avatarUrl = url;
    target.changed(url);
    show();
  };
  change.addEventListener("click", () => {
    input.value = "";
    input.click();
  });
  input.addEventListener("change", () => {
    const file = input.files?.[0];
    if (file === undefined) return;
    error.textContent = "";
    status.textContent = "";
    change.disabled = true;
    decode(file).then(async (img) => {
      if (signal.aborted) return;
      const chosen = await cropModal(img, async (c) => {
        const png = await cropToPng(img, c);
        const r = await api<{ avatarUrl: string }>("PUT", target.path, png);
        if (!signal.aborted) changed(r.avatarUrl);
      });
      URL.revokeObjectURL(img.src);
      if (chosen !== null) status.textContent = "Picture saved.";
    }).catch((e: unknown) => {
      error.textContent = message(e);
    }).finally(() => {
      change.disabled = false;
    });
  });
  remove.addEventListener("click", () => {
    error.textContent = "";
    status.textContent = "";
    void confirmModal(target.removeQuestion, { okLabel: "Remove", danger: true, signal }).then(async (yes) => {
      if (!yes) return;
      remove.disabled = true;
      try {
        await api("DELETE", target.path);
        changed(undefined);
        status.textContent = "Picture removed.";
      } catch (e) {
        error.textContent = message(e);
      } finally {
        remove.disabled = false;
      }
    });
  });
  show();
  return h("div", { class: "avatar-controls" },
    h("div", { class: "avatar-row" }, current, h("div", { class: "avatar-actions" }, change, remove, input)),
    status, error);
}

/**
 * Fills Settings → Account's "Profile picture" section (`root`) with {@link avatarControls} for the
 * signed-in user. `me` is updated in place, and the header and the rest of the page follow at once.
 */
export function setUpAvatarSection(root: HTMLElement, me: MeUser, signal: AbortSignal): void {
  root.replaceChildren(h("h3", { text: "Profile picture" }), avatarControls({
    userId: me.id,
    name: me.name,
    avatarUrl: me.avatarUrl,
    path: "/api/me/avatar",
    removeQuestion: "Remove your profile picture?",
    changed: (url) => ownAvatarChanged(me, url),
    signal,
  }));
}

/** The signed-in user's own picture changed in this page (`me` updated, header and page follow). */
export function ownAvatarChanged(me: MeUser, url: string | undefined): void {
  if (url === undefined) delete me.avatarUrl;
  else me.avatarUrl = url;
  avatarChanged(me.id, url);
  renderNav(me);
}
