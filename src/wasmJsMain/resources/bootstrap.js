// WebKit 27 does not present Skiko frames dispatched with the app's callback object (#17).
// See docs/web-app/IOS27_WHITE_SCREEN.md.
const nativeRequestAnimationFrame = window.requestAnimationFrame.bind(window);
window.requestAnimationFrame = (callback) => nativeRequestAnimationFrame((timestamp) => callback(timestamp));

// A minimal Wasm GC module containing a struct type; unsupported engines reject it during validation.
const gcProbe = new Uint8Array([0, 97, 115, 109, 1, 0, 0, 0, 1, 3, 1, 95, 0]);
const startup = document.getElementById("startup");
const app = document.getElementById("app");

if (typeof WebAssembly !== "object" || !WebAssembly.validate(gcProbe)) {
    startup.textContent = "This browser does not support WebAssembly GC. Update your browser to use RunningCoach.";
} else {
    const observer = new MutationObserver(() => {
        if (app.querySelector("canvas")) {
            startup.remove();
            observer.disconnect();
        }
    });
    observer.observe(app, { childList: true, subtree: true });

    const script = document.createElement("script");
    script.src = "RunningCoach.js";
    script.onerror = () => {
        observer.disconnect();
        startup.textContent = "Could not load RunningCoach. Check your connection and reload.";
    };
    document.body.append(script);
}
