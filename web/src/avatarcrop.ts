// The profile picture crop (docs/ui.md#profile-pictures): the maths behind the crop modal, with no
// DOM so Node tests can import it. The crop is a square anywhere in the image, in the image's own
// pixels (x, y, size); the modal shows the whole image scaled to fit (`scale` display px per source
// px) with the square on it.

/** A square in the image's own pixels. */
export interface Crop {
  x: number;
  y: number;
  size: number;
}

/** A corner handle of the square. */
export type Corner = "nw" | "ne" | "sw" | "se";

/** The smallest square, in source pixels (smaller images: their short side). */
export const MIN_CROP = 32;
/** The largest picture the page uploads (the server makes 256×256 from it). */
export const MAX_UPLOAD = 512;

/** The scale that shows a `iw`×`ih` image whole inside a `boxW`×`boxH` area (small images are enlarged). */
export function fitScale(iw: number, ih: number, boxW: number, boxH: number): number {
  if (iw <= 0 || ih <= 0 || boxW <= 0 || boxH <= 0) return 1;
  return Math.min(boxW / iw, boxH / ih);
}

/** The smallest square size this image allows. */
export function minSize(iw: number, ih: number): number {
  return Math.max(1, Math.min(MIN_CROP, Math.floor(Math.min(iw, ih))));
}

/** The largest centred square: the starting crop. */
export function initialCrop(iw: number, ih: number): Crop {
  const size = Math.max(1, Math.floor(Math.min(iw, ih)));
  return { x: Math.floor((iw - size) / 2), y: Math.floor((ih - size) / 2), size };
}

function clamp(v: number, lo: number, hi: number): number {
  return v < lo ? lo : v > hi ? hi : v;
}

/** `c` made valid: whole pixels, at least `minSize`, inside the image. */
export function clampCrop(c: Crop, iw: number, ih: number): Crop {
  const max = Math.max(1, Math.floor(Math.min(iw, ih)));
  const size = clamp(Math.round(c.size), minSize(iw, ih), max);
  return { x: clamp(Math.round(c.x), 0, iw - size), y: clamp(Math.round(c.y), 0, ih - size), size };
}

/** The crop moved by (dx, dy) source pixels from `start` (a drag inside it); stays inside the image. */
export function moveCrop(start: Crop, dx: number, dy: number, iw: number, ih: number): Crop {
  return clampCrop({ x: start.x + dx, y: start.y + dy, size: start.size }, iw, ih);
}

/**
 * The crop resized by dragging `corner` by (dx, dy) source pixels from `start`: the opposite corner
 * stays where it is, the square grows by the drag's component along the diagonal, never past the
 * image's edges and never below `minSize`.
 */
export function resizeCorner(start: Crop, corner: Corner, dx: number, dy: number, iw: number, ih: number): Crop {
  const right = start.x + start.size;
  const bottom = start.y + start.size;
  const sx = corner === "ne" || corner === "se" ? 1 : -1;
  const sy = corner === "sw" || corner === "se" ? 1 : -1;
  // The anchor is the opposite corner; the room left from it towards the dragged corner.
  const ax = sx > 0 ? start.x : right;
  const ay = sy > 0 ? start.y : bottom;
  const roomX = sx > 0 ? iw - ax : ax;
  const roomY = sy > 0 ? ih - ay : ay;
  const max = Math.max(1, Math.floor(Math.min(roomX, roomY)));
  const wanted = start.size + (sx * dx + sy * dy) / 2;
  const size = clamp(Math.round(wanted), Math.min(minSize(iw, ih), max), max);
  return { x: sx > 0 ? ax : ax - size, y: sy > 0 ? ay : ay - size, size };
}

/** How far one arrow key moves or resizes the square: about 1% of the image's short side, at least 1 px. */
export function keyStep(iw: number, ih: number): number {
  return Math.max(1, Math.round(Math.min(iw, ih) / 100));
}

/**
 * The crop after a key on the square: arrows move it, Shift+arrows resize it around its centre
 * (Right/Down grow it, Left/Up shrink it). `undefined` for other keys.
 */
export function keyCrop(c: Crop, key: string, shift: boolean, iw: number, ih: number): Crop | undefined {
  const step = keyStep(iw, ih);
  let dx = 0;
  let dy = 0;
  if (key === "ArrowLeft" || key === "Left") dx = -1;
  else if (key === "ArrowRight" || key === "Right") dx = 1;
  else if (key === "ArrowUp" || key === "Up") dy = -1;
  else if (key === "ArrowDown" || key === "Down") dy = 1;
  else return undefined;
  if (!shift) return moveCrop(c, dx * step, dy * step, iw, ih);
  const grow = (dx > 0 || dy > 0 ? 1 : -1) * 2 * step;
  const max = Math.max(1, Math.floor(Math.min(iw, ih)));
  const size = clamp(c.size + grow, minSize(iw, ih), max);
  const half = (size - c.size) / 2;
  return clampCrop({ x: c.x - half, y: c.y - half, size }, iw, ih);
}

/** Where the square is drawn: display pixels from the shown image's top-left. */
export function toDisplay(c: Crop, scale: number): { left: number; top: number; size: number } {
  return { left: c.x * scale, top: c.y * scale, size: c.size * scale };
}

/** A distance in display pixels as source pixels. */
export function toSource(displayPx: number, scale: number): number {
  return scale > 0 ? displayPx / scale : 0;
}

/**
 * What a press at (px, py) display pixels grabs: a corner (within `grab` px of it), the square
 * itself (inside it: a move), or nothing.
 */
export function hitTest(c: Crop, scale: number, px: number, py: number, grab: number): Corner | "move" | undefined {
  const d = toDisplay(c, scale);
  const corners: [Corner, number, number][] = [["nw", d.left, d.top], ["ne", d.left + d.size, d.top],
    ["sw", d.left, d.top + d.size], ["se", d.left + d.size, d.top + d.size]];
  let best: Corner | undefined;
  let bestDist = Infinity;
  for (const [name, cx, cy] of corners) {
    const dist = Math.max(Math.abs(px - cx), Math.abs(py - cy));
    if (dist <= grab && dist < bestDist) {
      best = name;
      bestDist = dist;
    }
  }
  if (best !== undefined) return best;
  if (px >= d.left && px <= d.left + d.size && py >= d.top && py <= d.top + d.size) return "move";
  return undefined;
}

/** The uploaded picture's width and height: the square's size, at most `MAX_UPLOAD`. */
export function uploadSize(c: Crop): number {
  return Math.max(1, Math.min(c.size, MAX_UPLOAD));
}

/** The square as the screen reader hears it. */
export function cropText(c: Crop, iw: number, ih: number): string {
  return c.size + " by " + c.size + " pixels at " + c.x + ", " + c.y + " of " + iw + " by " + ih;
}
