# ChatVault

**ChatVault** is a local-only Android app (Kotlin, Jetpack Compose, Material 3, Room) that lets you save any chat conversation live from any chat app (WhatsApp, Telegram, Instagram, AI chat apps, etc.) so a copy survives on your device even if an account is banned, disconnected, or a chat is deleted.

## How it works

1. Open **ChatVault** and complete the **Setup & Permissions** screen.
2. Tap **Show Bubble** to start the floating bubble foreground service.
3. Open any chat app and tap the floating bubble → it expands into **▶ Save** and **✕ Close**.
4. Tap **▶ Save** to begin a live capture session:
   - The bubble turns **red** and displays a live count of captured messages.
   - A persistent notification appears with a **Stop** button.
   - `ChatCaptureAccessibilityService` reads visible text nodes from the active window (`rootInActiveWindow`), filters out UI noise, extracts the chat title from the top bar, deduplicates scrolled messages, and saves new messages to Room in real time.
5. Tap the red bubble (or **Stop** in the notification) to finish and save the session.
6. Inside ChatVault, browse, search, rename, delete, or export sessions as `.txt` or `.md` via the Android share sheet.

## Privacy guarantee

- **No `INTERNET` permission** in `AndroidManifest.xml`.
- **No analytics, no cloud sync, no accounts.**
- **No silent monitoring:** `ChatCaptureAccessibilityService.onAccessibilityEvent()` returns immediately unless you explicitly tapped **Save**.
- **Single-app lock:** If you switch away from the app where capture started, capturing pauses rather than mixing two different chats into one session.

## Permissions explained

| Permission | Why it is needed |
| --- | --- |
| `SYSTEM_ALERT_WINDOW` | Displays the draggable floating bubble on top of other apps. |
| `BIND_ACCESSIBILITY_SERVICE` | Reads visible chat text nodes **only** while a capture session is active. |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | Keeps the floating bubble service alive reliably. |
| `POST_NOTIFICATIONS` | Shows a persistent notification with a **Stop** action during capture. |

## Project structure

```
app/src/main/java/com/chatvault/app/
├── ChatVaultApp.kt
├── MainActivity.kt
├── data/
│   ├── entity/ (SessionEntity, MessageEntity)
│   ├── dao/ (SessionDao, MessageDao)
│   ├── ChatVaultDatabase.kt
│   └── ChatVaultRepository.kt
├── service/
│   ├── CaptureState.kt
│   ├── ChatCaptureAccessibilityService.kt
│   └── FloatingBubbleService.kt
├── util/
│   ├── AppNameResolver.kt
│   ├── MessageDeduplicator.kt
│   ├── NodeTextExtractor.kt
│   ├── ExportHelper.kt
│   └── PermissionUtils.kt
└── ui/
    ├── theme/ (Color, Type, Theme)
    ├── components/ (CommonComponents)
    ├── navigation/ (ChatVaultNavHost)
    └── screens/ (HomeScreen, SessionScreen, SetupScreen)
```

## How to build & run

1. Open `/home/antigravity/ChatVault` in **Android Studio** (Koala / Ladybug or newer) with JDK 17.
2. Let Gradle sync (downloads AGP `8.7.2`, Kotlin `2.0.21`, Compose BOM `2024.12.01`, Room `2.6.1`).
3. Connect an Android device or emulator (API 26+ / Android 8.0+).
4. Press **Run ▶** (or run `./gradlew assembleDebug` / `gradle assembleDebug`).

## Known limitations

- Captures only text that passes on screen during the active capture session.
- Media attachments and voice notes cannot be downloaded from other apps; when detectable via accessibility descriptions, they are recorded as placeholders like `[image]`, `[voice message]`, `[video]`, `[sticker]`, `[GIF]`, or `[file]`.
- Because different chat apps structure their view hierarchies differently, sender attribution (me vs. other) is not reliably available across all apps without app-specific scrapers.
- On some OEM skins (MIUI, OneUI, ColorOS), you may need to disable battery optimization for ChatVault if the system aggressively kills background services.

