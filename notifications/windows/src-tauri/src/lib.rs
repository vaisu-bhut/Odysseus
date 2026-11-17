//! Calm Inbox: a small window in the bottom-right corner of the screen that shows messages
//! sent from the phone, and the notes written on it. It lives in the tray, starts with Windows,
//! and only one copy runs. The page in ../src does the talking to the inbox and the notes service;
//! this side handles the window, the tray, start-with-Windows, Windows notifications, opening
//! links, and (if you choose a folder) keeping each note there as a file.

use std::fs;
use std::path::PathBuf;

use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, LogicalPosition, Manager, WebviewWindow, WindowEvent};
use tauri_plugin_autostart::{MacosLauncher, ManagerExt};
use tauri_plugin_notification::NotificationExt;
use tauri_plugin_opener::OpenerExt;

const TRAY_ID: &str = "main";
const MARGIN: f64 = 12.0;

/// Puts the window in the bottom-right corner of the screen area the page reports (the work
/// area, so it sits above the taskbar), then shows it.
#[tauri::command]
fn place_bottom_right(window: WebviewWindow, left: f64, top: f64, width: f64, height: f64) -> Result<(), String> {
    let scale = window.scale_factor().map_err(|e| e.to_string())?;
    let size = window.outer_size().map_err(|e| e.to_string())?;
    let w = size.width as f64 / scale;
    let h = size.height as f64 / scale;
    let x = (left + width - w - MARGIN).max(left);
    let y = (top + height - h - MARGIN).max(top);
    window.set_position(LogicalPosition::new(x, y)).map_err(|e| e.to_string())?;
    window.show().map_err(|e| e.to_string())?;
    Ok(())
}

#[tauri::command]
fn set_pinned(window: WebviewWindow, pinned: bool) -> Result<(), String> {
    window.set_always_on_top(pinned).map_err(|e| e.to_string())
}

#[tauri::command]
fn hide_window(window: WebviewWindow) -> Result<(), String> {
    window.hide().map_err(|e| e.to_string())
}

#[tauri::command]
fn get_autostart(app: AppHandle) -> bool {
    app.autolaunch().is_enabled().unwrap_or(false)
}

#[tauri::command]
fn set_autostart(app: AppHandle, enabled: bool) -> Result<bool, String> {
    let launcher = app.autolaunch();
    if enabled {
        launcher.enable().map_err(|e| e.to_string())?;
    } else {
        launcher.disable().map_err(|e| e.to_string())?;
    }
    Ok(launcher.is_enabled().unwrap_or(false))
}

#[tauri::command]
fn notify(app: AppHandle, title: String, body: String) -> Result<(), String> {
    app.notification().builder().title(title).body(body).show().map_err(|e| e.to_string())
}

/// Opens web links from messages in the default browser. Nothing else can be opened.
#[tauri::command]
fn open_url(app: AppHandle, url: String) -> Result<(), String> {
    if !(url.starts_with("https://") || url.starts_with("http://")) {
        return Err("Only web links can be opened.".into());
    }
    app.opener().open_url(url, None::<&str>).map_err(|e| e.to_string())
}

#[tauri::command]
fn set_unread(app: AppHandle, count: u32) {
    if let Some(tray) = app.tray_by_id(TRAY_ID) {
        let tip = if count == 0 { "Calm Inbox".to_string() } else { format!("Calm Inbox: {count} new") };
        let _ = tray.set_tooltip(Some(tip));
    }
}

/// One-time setup without typing the token: tools\set-inbox.ps1 writes setup.json into the app's
/// config folder; the page reads it once, saves the settings, and the file is deleted.
#[tauri::command]
fn take_setup_file(app: AppHandle) -> Option<serde_json::Value> {
    let path = app.path().app_config_dir().ok()?.join("setup.json");
    let text = fs::read_to_string(&path).ok()?;
    let _ = fs::remove_file(&path);
    serde_json::from_str(&text).ok()
}

/// Same for the notes service: tools\set-notes.ps1 writes notes-setup.json.
#[tauri::command]
fn take_notes_setup_file(app: AppHandle) -> Option<serde_json::Value> {
    let path = app.path().app_config_dir().ok()?.join("notes-setup.json");
    let text = fs::read_to_string(&path).ok()?;
    let _ = fs::remove_file(&path);
    serde_json::from_str(&text).ok()
}

// ------------------------------------------------------------------ notes as files

/// The folder chosen in Settings is kept here, on this side, so the page can only ever write
/// plain file names inside that one folder.
fn notes_folder_marker(app: &AppHandle) -> Option<PathBuf> {
    Some(app.path().app_config_dir().ok()?.join("notes-folder.txt"))
}

fn notes_folder(app: &AppHandle) -> Option<PathBuf> {
    let text = fs::read_to_string(notes_folder_marker(app)?).ok()?;
    let path = PathBuf::from(text.trim());
    if path.is_absolute() && path.is_dir() { Some(path) } else { None }
}

/// Sets (or, with an empty string, clears) the folder notes are kept in. Returns it as saved.
#[tauri::command]
fn set_notes_folder(app: AppHandle, folder: String) -> Result<String, String> {
    let marker = notes_folder_marker(&app).ok_or("No settings folder.")?;
    let folder = folder.trim().trim_matches('"');
    if folder.is_empty() {
        let _ = fs::remove_file(&marker);
        return Ok(String::new());
    }
    let path = PathBuf::from(folder);
    if !path.is_absolute() {
        return Err("Use the full path of a folder, for example C:\\Users\\you\\OneDrive\\Notes".into());
    }
    fs::create_dir_all(&path).map_err(|e| format!("That folder cannot be used: {e}"))?;
    if let Some(dir) = marker.parent() {
        let _ = fs::create_dir_all(dir);
    }
    fs::write(&marker, path.to_string_lossy().as_bytes()).map_err(|e| e.to_string())?;
    Ok(path.display().to_string())
}

/// A plain .md or .m4a file name: no folders, no "..", nothing Windows forbids in names.
fn valid_note_file_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 200
        && (name.ends_with(".md") || name.ends_with(".m4a"))
        && !name.starts_with('.')
        && !name.contains("..")
        && !name.chars().any(|c| c.is_control() || "/\\:*?\"<>|".contains(c))
}

/// Writes one note file into the chosen folder. The page sends raw bytes: the file name's length
/// (4 bytes, big-endian), the name (UTF-8), then the file's contents.
#[tauri::command]
fn write_note_file(app: AppHandle, request: tauri::ipc::Request<'_>) -> Result<(), String> {
    let folder = notes_folder(&app).ok_or("No notes folder is set.")?;
    let tauri::ipc::InvokeBody::Raw(body) = request.body() else {
        return Err("No file contents.".into());
    };
    if body.len() < 4 || body.len() > 30 * 1024 * 1024 {
        return Err("File missing or too large.".into());
    }
    let name_len = u32::from_be_bytes([body[0], body[1], body[2], body[3]]) as usize;
    let name = body
        .get(4..4 + name_len)
        .and_then(|b| std::str::from_utf8(b).ok())
        .ok_or("Bad file name.")?;
    if !valid_note_file_name(name) {
        return Err("Bad file name.".into());
    }
    let bytes = &body[4 + name_len..];
    let part = folder.join(format!("{name}.part"));
    fs::write(&part, bytes).map_err(|e| e.to_string())?;
    // Replaces an older copy of the same file in one step.
    fs::rename(&part, folder.join(&name)).map_err(|e| e.to_string())
}

#[tauri::command]
fn remove_note_file(app: AppHandle, name: String) -> Result<(), String> {
    let folder = notes_folder(&app).ok_or("No notes folder is set.")?;
    if !valid_note_file_name(&name) {
        return Err("Bad file name.".into());
    }
    match fs::remove_file(folder.join(&name)) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e.to_string()),
        _ => Ok(()),
    }
}

fn show_main(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

fn toggle_main(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        if window.is_visible().unwrap_or(false) {
            let _ = window.hide();
        } else {
            show_main(app);
        }
    }
}

/// The window appears and disappears at once, without Windows' fade.
#[cfg(windows)]
fn no_window_fade(window: &WebviewWindow) {
    #[link(name = "dwmapi")]
    extern "system" {
        fn DwmSetWindowAttribute(hwnd: isize, attribute: u32, value: *const core::ffi::c_void, size: u32) -> i32;
    }
    const DWMWA_TRANSITIONS_FORCEDISABLED: u32 = 3;
    if let Ok(hwnd) = window.hwnd() {
        let disabled: i32 = 1;
        // SAFETY: a valid window handle and a 4-byte BOOL, as the API expects.
        unsafe {
            DwmSetWindowAttribute(hwnd.0 as isize, DWMWA_TRANSITIONS_FORCEDISABLED, &disabled as *const i32 as *const _, 4);
        }
    }
}

#[cfg(not(windows))]
fn no_window_fade(_window: &WebviewWindow) {}

/// Turns on start-with-Windows the first time the widget runs. After that the setting in the
/// widget decides, so turning it off sticks.
fn enable_autostart_once(app: &AppHandle) {
    let Ok(dir) = app.path().app_config_dir() else { return };
    let marker = dir.join("autostart-set");
    if marker.exists() {
        return;
    }
    let _ = fs::create_dir_all(&dir);
    if app.autolaunch().enable().is_ok() {
        let _ = fs::write(marker, b"1");
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        // Must come first: a second launch just brings the running widget forward.
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show_main(app)))
        .plugin(tauri_plugin_autostart::init(MacosLauncher::LaunchAgent, Some(vec!["--autostart"])))
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init())
        .invoke_handler(tauri::generate_handler![
            place_bottom_right,
            set_pinned,
            hide_window,
            get_autostart,
            set_autostart,
            notify,
            open_url,
            set_unread,
            take_setup_file,
            take_notes_setup_file,
            set_notes_folder,
            write_note_file,
            remove_note_file
        ])
        .setup(|app| {
            enable_autostart_once(app.handle());
            if let Some(window) = app.get_webview_window("main") {
                no_window_fade(&window);
            }

            let show = MenuItem::with_id(app, "show", "Show inbox", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "Quit Calm Inbox", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show, &quit])?;
            let mut tray = TrayIconBuilder::with_id(TRAY_ID)
                .tooltip("Calm Inbox")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, event| match event.id.as_ref() {
                    "show" => show_main(app),
                    "quit" => app.exit(0),
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = event {
                        toggle_main(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            tray.build(app)?;
            Ok(())
        })
        // Closing the window hides it to the tray; Quit is in the tray menu.
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .run(tauri::generate_context!())
        .expect("Calm Inbox could not start");
}
