# Desk Launcher

A Windows-style desktop home screen for Android phones, made for touch: a desktop with
app icons, a taskbar with a Start button, a Start menu with search and all your apps,
long-press menus in place of right-click, and a calendar flyout on the clock.

## Install

1. Open the latest release on your phone and download the `.apk`.
2. Open the file. Android asks to allow installs from your browser the first time.
3. Open Desk Launcher, then tap **Make it my home screen** and pick it.

Every push to `main` builds a new release. Each build uses the same signing key, so a new
version installs over the old one.

## How it works

- `app/src/main/assets/launcher.html` draws the whole launcher (desktop, taskbar, Start
  menu, settings window).
- `MainActivity.kt` hosts it in a WebView and gives it what a web page can't do: the list
  of installed apps, their icons (served from `https://desk.icons/...`), launching apps
  full screen or in a pop-up window, opening system screens, and hiding the status bar.

## Windows-style taskbar

With **Appear on top** allowed, the taskbar, Start menu and calendar run in an overlay window,
so they stay above app windows. With **Usage access** allowed, apps you have open show on the
taskbar next to your pinned apps. App windows themselves use Samsung's pop-up frame; Android
doesn't let a launcher draw its own title bar on other apps.

## Two editions

Each release has two install files:

- `DeskLauncher-0.2.N.apk`: the normal launcher. Install it on the phone.
- `DeskLauncher-0.2.N-titlebars-adb.apk`: adds experimental Windows-style title bars on pop-up
  windows. It uses Accessibility, which Google Play Protect blocks for apps installed from a
  browser or file manager in some countries, so install it from a computer:
  `adb install -r DeskLauncher-0.2.N-titlebars-adb.apk`.

## Options

Long-press the desktop and pick **Launcher settings** (it opens as its own screen): style (Windows or Luxury glass),
wallpaper (or your phone's own), accent color, theme, icon size and shape, taskbar
alignment and icon size, pop-up windows and their size, hiding the notification bar,
swipe gestures, and transparency and animation effects.

`app/debug.keystore` is a throwaway debug key with the standard `android` password, kept
in the repo so updates install over each other. Use your own key for anything you publish.
