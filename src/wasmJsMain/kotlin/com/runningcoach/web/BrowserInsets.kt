package com.runningcoach.web

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.ScreenInsets

/**
 * The page's [ScreenInsets], kept current: the safe area the browser reports through `env(safe-area-inset-*)` (read
 * from a hidden probe element styled in app.css, as the page's CSP allows no inline styles) and the on-screen keyboard,
 * the part of the window the visual viewport no longer covers (G7, G8).
 */
internal object BrowserInsets {
    private val insets = mutableStateOf(ScreenInsets())
    private var watching = false

    val state: State<ScreenInsets>
        get() {
            if (!watching) {
                watching = true
                watchInsets { top, right, bottom, left, keyboard ->
                    val next = ScreenInsets(top.dp, bottom.dp, left.dp, right.dp, keyboard.dp)
                    if (next != insets.value) insets.value = next
                }
            }
            return insets
        }
}

/**
 * Calls [onChange] with the safe-area insets (top, right, bottom, left) and the keyboard's height in CSS px, now and on
 * every resize. A pinch zoom also shrinks the visual viewport, so its scale is taken out; under 80 px is a
 * browser bar sliding, not a keyboard.
 */
private fun watchInsets(onChange: (Double, Double, Double, Double, Double) -> Unit): Unit =
    js(
        """
        {
            const probe = document.createElement('div');
            probe.className = 'safe-area-probe';
            probe.setAttribute('aria-hidden', 'true');
            document.body.appendChild(probe);
            const read = () => {
                const s = getComputedStyle(probe);
                const vv = window.visualViewport;
                const covered = vv ? Math.max(0, window.innerHeight - vv.height * vv.scale) : 0;
                onChange(
                    parseFloat(s.paddingTop) || 0,
                    parseFloat(s.paddingRight) || 0,
                    parseFloat(s.paddingBottom) || 0,
                    parseFloat(s.paddingLeft) || 0,
                    covered < 80 ? 0 : covered,
                );
            };
            window.addEventListener('resize', read);
            window.addEventListener('orientationchange', read);
            if (window.visualViewport) window.visualViewport.addEventListener('resize', read);
            read();
        }
        """,
    )
