// Touch gestures Playwright has no API for: a held press, a drag after it and a swipe. Chromium gets real touch input
// through the DevTools protocol, so the browser's own gesture handling (touch-action) applies; WebKit and Firefox get
// touch pointer events dispatched on Compose's canvas, which is what Compose listens to.
import { expect } from "@playwright/test";

/** Longer than any platform's long-press timeout. */
export const HOLD_MS = 900;

/** Moves are sent this many at a time, about a frame apart. */
const STEPS = 12;

/** Well past any touch slop, in CSS px. */
const MIN_DRAG = 60;

async function input(page) {
    if (page.context().browser()?.browserType().name() === "chromium") {
        const cdp = await page.context().newCDPSession(page);
        const send = (type, point) => cdp.send("Input.dispatchTouchEvent", { type, touchPoints: point ? [{ x: point.x, y: point.y }] : [] });
        return {
            down: (p) => send("touchStart", p),
            move: (p) => send("touchMove", p),
            up: () => send("touchEnd"),
            close: () => cdp.detach(),
        };
    }
    let last = null;
    const fire = (type, p, buttons) => page.evaluate(({ type, p, buttons }) => {
        const host = [...document.querySelectorAll("*")].find((e) => e.shadowRoot && e.shadowRoot.querySelector("canvas"));
        const canvas = host.shadowRoot.querySelector("canvas");
        canvas.dispatchEvent(new PointerEvent(type, {
            pointerId: 7, pointerType: "touch", isPrimary: true, clientX: p.x, clientY: p.y, buttons, button: buttons ? 0 : -1,
            width: 10, height: 10, pressure: buttons ? 0.5 : 0, bubbles: true, cancelable: true, composed: true,
        }));
    }, { type, p, buttons });
    return {
        down: (p) => fire("pointerdown", (last = p), 1),
        move: (p) => fire("pointermove", (last = p), 1),
        up: () => fire("pointerup", last, 0),
        close: async () => {},
    };
}

async function moveAlong(page, touch, from, to) {
    for (let i = 1; i <= STEPS; i++) {
        await touch.move({ x: from.x + ((to.x - from.x) * i) / STEPS, y: from.y + ((to.y - from.y) * i) / STEPS });
        await page.waitForTimeout(16);
    }
}

/**
 * Waits until [locator]'s box has held still for three reads in a row: layout may still be settling (content loading
 * above it, a scroll), and the accessibility DOM the box comes from follows the canvas with some delay.
 */
async function settled(locator) {
    const seen = [];
    await expect.poll(async () => {
        seen.push(JSON.stringify(await locator.boundingBox()));
        return seen.length >= 3 && seen.slice(-3).every((box) => box === seen.at(-1));
    }, { intervals: [300] }).toBe(true);
}

/** A tap by touch at the centre of [locator], once it holds still. */
export async function tap(page, locator) {
    await settled(locator);
    const at = await centre(locator);
    await page.touchscreen.tap(at.x, at.y);
    // Let Compose take the tap in before the next gesture; one too soon can land mid-recomposition.
    await page.waitForTimeout(300);
}

/** Presses at [from], holds past the long-press timeout, drags to [to] and lets go there. */
export async function longPressDrag(page, from, to = from) {
    const touch = await input(page);
    await touch.down(from);
    await page.waitForTimeout(HOLD_MS);
    if (to.x !== from.x || to.y !== from.y) await moveAlong(page, touch, from, to);
    await page.waitForTimeout(100);
    await touch.up();
    await touch.close();
}

/** A swipe from [from] to [to] that rests there before it lets go, so it scrolls without a fling. */
export async function swipe(page, from, to) {
    const touch = await input(page);
    await touch.down(from);
    await moveAlong(page, touch, from, to);
    await page.waitForTimeout(150);
    await touch.up();
    await touch.close();
}

/** Whether [locator]'s box lies wholly inside the viewport. */
export async function inViewport(page, locator) {
    const box = await locator.boundingBox();
    const { width, height } = page.viewportSize();
    return !!box && box.width >= 1 && box.height >= 1 && box.x >= -0.5 && box.y >= -0.5 &&
        box.x + box.width <= width + 0.5 && box.y + box.height <= height + 0.5;
}

/**
 * Whether [locator]'s box is in view and its centre in the middle band of the viewport, clear of pinned headers (the
 * phone Calendar's month, arrows and Today take about a fifth of a 320 by 568 screen) and footers.
 */
async function inBand(page, locator) {
    const box = await locator.boundingBox();
    const { height } = page.viewportSize();
    const y = box && box.y + box.height / 2;
    return !!box && (await inViewport(page, locator)) && y >= height * 0.25 && y <= height * 0.6;
}

/**
 * Scrolls Compose's page by touch drags along its right edge until it sits in the middle of the viewport: the
 * canvas does not scroll for the browser's own scrollIntoView. Each drag rests before it lets go, so nothing flings.
 * When a drag there moves nothing, as beside a sheet narrower than the window, the next drags run just beside
 * [locator] instead, inside whatever scrolls it.
 */
export async function bringIntoView(page, locator) {
    const { width, height } = page.viewportSize();
    let lane = 0;
    for (let i = 0; i < 40 && !(await inBand(page, locator)); i++) {
        const box = await locator.boundingBox();
        if (!box) break;
        const wanted = Math.max(-height * 0.4, Math.min(height * 0.4, height * 0.4 - (box.y + box.height / 2)));
        // Never less than a drag: a press that hardly moves would tap whatever is under it.
        const by = Math.sign(wanted || 1) * Math.max(Math.abs(wanted), MIN_DRAG);
        // The page's right padding holds no control that could take the drag; its scrollbar sits at the very edge.
        const x = [width - 16, Math.min(width - 16, box.x + box.width + 12), Math.max(16, box.x - 12)][lane];
        const from = { x, y: height * 0.5 - by / 2 };
        await swipe(page, from, { x, y: from.y + by });
        await settled(locator);
        if (JSON.stringify(await locator.boundingBox()) === JSON.stringify(box)) {
            // Fixed (the rail) or at the end of the page: in view is as far as it goes.
            if (await inViewport(page, locator)) return;
            if (++lane > 2) break;
        }
    }
    await expect.poll(() => inBand(page, locator)).toBe(true);
}

/** The centre of [locator]'s box. */
export async function centre(locator) {
    const box = await locator.boundingBox();
    if (!box) throw new Error(`no box for ${locator}`);
    return { x: box.x + box.width / 2, y: box.y + box.height / 2 };
}
