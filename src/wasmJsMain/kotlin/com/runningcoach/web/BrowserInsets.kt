package com.runningcoach.web

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.ScreenInsets

/**
 * The page's [ScreenInsets], kept current: the safe area the browser reports through `env(safe-area-inset-*)` (read
 * from a hidden probe element styled in app.css, as the page's CSP allows no inline styles) and the on-screen keyboard,
 * over the window or shortening it (G7, G8).
 */
internal object BrowserInsets {
    private val insets = mutableStateOf(ScreenInsets())
    private var watching = false

    val state: State<ScreenInsets>
        get() {
            if (!watching) {
                watching = true
                watchInsets(KEYBOARD_HOLD_MS) { top, right, bottom, left, keyboard, resized ->
                    val next = ScreenInsets(top.dp, bottom.dp, left.dp, right.dp, keyboard.dp, resized.dp)
                    if (next != insets.value) insets.value = next
                }
            }
            return insets
        }
}

/**
 * Calls [onChange] with the safe-area insets (top, right, bottom, left), the keyboard's height over the window and how
 * much it shortened the window, in CSS px, now and on every resize and focus change. Over the window: what the visual
 * viewport no longer covers (a pinch zoom also shrinks it, so its scale is taken out). Shortened: while a text field has
 * focus (Compose's is a contenteditable in its canvas host's shadow root), how far the window falls short of the
 * tallest it has been at this width; a new width, as on turning the phone, starts again. Once a field lets go, the
 * keyboard takes a moment to slide away, so the shortening holds until the window grows back, or for at most [hold] ms
 * should it never (the window itself was made shorter). The letting go is seen on the next read, as focus moving
 * within the shadow root reaches no listener here: the keyboard sliding away resizes the window. Under 80 px is a
 * browser bar sliding, not a keyboard.
 */
private fun watchInsets(
    hold: Int,
    onChange: (Double, Double, Double, Double, Double, Double) -> Unit,
): Unit =
    js(
        """
        {
            const probe = document.createElement('div');
            probe.className = 'safe-area-probe';
            probe.setAttribute('aria-hidden', 'true');
            document.body.appendChild(probe);
            let width = window.innerWidth;
            let tallest = window.innerHeight;
            let typed = false;
            let holds = 0;
            let holding = 0;
            const editing = () => {
                let a = document.activeElement;
                while (a && a.shadowRoot && a.shadowRoot.activeElement) a = a.shadowRoot.activeElement;
                return !!a && (a.isContentEditable || a.tagName === 'INPUT' || a.tagName === 'TEXTAREA');
            };
            const read = () => {
                if (window.innerWidth !== width) {
                    width = window.innerWidth;
                    tallest = window.innerHeight;
                    holding = 0;
                }
                if (window.innerHeight > tallest) tallest = window.innerHeight;
                const gap = tallest - window.innerHeight;
                const typing = editing();
                if (typed && !typing && gap >= 80) {
                    const hand = ++holds;
                    holding = hand;
                    setTimeout(() => {
                        if (holding === hand) {
                            holding = 0;
                            read();
                        }
                    }, hold);
                }
                typed = typing;
                const held = !typing && holding !== 0 && gap >= 80;
                if (!typing && !held) {
                    tallest = window.innerHeight;
                    holding = 0;
                }
                const s = getComputedStyle(probe);
                const vv = window.visualViewport;
                const covered = vv ? Math.max(0, window.innerHeight - vv.height * vv.scale) : 0;
                const shortened = typing || held ? gap : 0;
                onChange(
                    parseFloat(s.paddingTop) || 0,
                    parseFloat(s.paddingRight) || 0,
                    parseFloat(s.paddingBottom) || 0,
                    parseFloat(s.paddingLeft) || 0,
                    covered < 80 ? 0 : covered,
                    shortened < 80 ? 0 : shortened,
                );
            };
            window.addEventListener('resize', read);
            window.addEventListener('orientationchange', read);
            window.addEventListener('focusin', read);
            window.addEventListener('focusout', () => setTimeout(read, 0));
            if (window.visualViewport) window.visualViewport.addEventListener('resize', read);
            read();
        }
        """,
    )

/** The longest a field's letting go keeps the keyboard's shortening, waiting for the window to grow back. */
private const val KEYBOARD_HOLD_MS = 1500
