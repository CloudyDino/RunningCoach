#[path = "src/registered_commands.rs"]
mod registered_commands;

fn main() {
    let attributes = tauri_build::Attributes::new()
        .app_manifest(tauri_build::AppManifest::new().commands(registered_commands::COMMANDS));
    tauri_build::try_build(attributes).expect("failed to build the Tauri application manifest");
}
