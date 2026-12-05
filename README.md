# Float Tools

Android app with independently configurable floating play/pause and auto-rotate buttons, a brightness dial, Chrome/Firefox tab controls, a Google Photos crop pad, and a macro recorder.

The integrated Float Tools app is at the repository root. Browser-tab controls are part of this app; the separate Tab Bubble project has been retired.

Enable Brightness in the app to drag to move, double-tap and drag around the dial for 0–100% manual brightness, tap for automatic brightness, or double-tap (without dragging) to toggle Android Extra Dim on or off. Triple-tap the floating dial to hide it. Use the Brightness switch or the home-screen widget to restore it. The app provides a 64–160 dp dial size slider. A sun icon indicates manual mode; a sun surrounded by an arrow indicates automatic mode; a crescent moon at the bottom of the dial with an indigo tint indicates Extra Dim is active. Brightness requires change-system-settings access.

Add **Float Tools** from your launcher's Widgets menu, or use **Add home-screen widget** in the app. By default:

- One tap toggles the floating play/pause button.
- Two taps toggle the floating auto-rotate button.

Repeat the same gesture to hide that tool. Keep consecutive taps less than 450 ms apart; the action runs 450 ms after the last tap so a double tap does not also toggle play/pause. Three taps toggle the brightness dial. The compact circular home-screen widget fits one launcher cell. All instances control the same tools. Unassigned tap counts do nothing except show a message.

**Four taps toggle Browser tabs** by default. In Float Tools, use the top-right **Permissions** button, then **Open tab-accessibility settings** to enable **Float Tools — browser tabs** once. This Android approval is separate from the old Tab Bubble app; disable that separate service when using the integrated tool to avoid duplicate widgets. The existing Float Tools home-screen widget does not need to be replaced. Existing custom tap assignments are preserved; if another tool already uses four taps, Browser tabs chooses an unused count, which can be changed in its card.

**Five taps toggle Photos crop** by default. Enable **Float Tools — photo crop** once from Permissions. The six-button pad appears only while Google Photos has Crop and rotate open. Clockwise and counterclockwise use the slider’s smallest step. Each direction moves the photo by the shortest drag Android still treats as a drag. If five taps is already assigned, Photos crop chooses an unused count.

**Six taps toggle Macros** by default. Enable **Float Tools — Macros and Snippets** in Permissions, then open the app you want to automate. Tap the floating bubble for **Record**, **Stop**, **Play**, and **Save**. Record from the current screen or point at a list item to make that item interchangeable. When Android omits an event, use **Teach tap** or **Teach hold** and point at the control. **Gesture** captures one stroke relative to a control.

On an item-based macro, **Play** opens a pointer. Drag it to a row and tap the pointer to run once. The pointer stays put for the next row. **Options → Step through** previews each control before acting. **Replace** reteaches the highlighted step. To share a preset across apps, record in the other app and add the recording to that preset when saving. Browser recordings automatically match only a verified site origin. If Android supplies just the browser, choose the recording for that run and preview the first target.

**Seven taps toggle Snippets** by default. In Float Tools, open **Snippets → Manage snippets** to see your saved entries. Add a **Short label** and the full **Text to insert**, which can span multiple lines. Tap an entry in the app to edit or remove it. To insert, focus a text field, then press and hold the floating **Aa** bubble. Your labels fan out around it like spokes. Slide to one and release to insert it, or release near the bubble to cancel. A tap shows the same spokes for tapping instead. Drag the bubble to move it. It snaps to the nearest side edge and stays semi-transparent until touched. The **Manage…** spoke opens the saved list. On Android 13 and later, browser editors can use the active keyboard connection. When the tool can only replace the entire field and the app hides the selection, it appends. The prompt stays in the editor for you to review and send.

**Options → Mark items** lets you mark rows while scrolling, then remove any from the review list before running the batch. Batch playback checks the list for duplicate matches first and advances after each selected row leaves the list. It pauses when it cannot verify identity or removal. This requires the app to expose distinguishable rows and accessible scroll actions. Use Aim for lists that lack those controls.

Browser-tab controls appear only over regular Chrome or Firefox. Tap the circle to close the active tab; drag the circle to move the whole widget. Swipe up on the rectangle to open the browser’s tabs / tab-groups viewer; the rectangle no longer moves the widget, so reposition it only by touching and dragging the circle. A mostly horizontal rectangle swipe selects **next on left, previous on right** by default. Turn on **Reverse left/right tab swipes** in the Browser tabs card for the opposite mapping. This preference persists and applies to both browsers. Direction locking, immediate circle taps, and the 1 ms injected toolbar gesture are retained. Keep the browser address bar visible. The 1 ms value is the injected stroke duration, not a guarantee about browser animation or reliable recognition in every browser version.

The notification's hide-all action and long-press hide-all gesture also disable Browser tabs, Photos crop, Macros, and Snippets. The browser-tabs service reads native browser controls on demand and does not save or transmit page content. The app has no internet permission. See [browser-tab validation](BROWSER_TABS.md) for exact checks and remaining device validation.

The dark app screen provides independent tap counts (1–8, unique per tool), 40–96 dp size sliders and color pickers for Media, Rotate, Browser tabs, and Photos crop. Macros and Snippets use 48–96 dp. Brightness uses a 64–160 dp dial slider. Browser-tab size scales the circle and rectangle together. Its selected color applies to both, with contrasting text on light colors. Appearance changes apply to visible controls and persist across app restarts. To swap tap counts, temporarily assign one tool an unused count.

Default colors match the selections captured from the Pixel 9 Pro: Media `#16168D`, Rotate `#FFC926`, and Browser tabs `#919191`. Photos crop defaults to `#188038`. These defaults apply when a tool has no saved color; custom saved colors continue to take precedence.

All access controls are under the **Permissions** button in the fixed top-right header. The page includes overlay access, change-system-settings access, playback-state access, browser-tab accessibility, photo-crop accessibility, notifications, and optional Extra Dim status/help. Status refreshes when returning from Android settings. Permission controls are no longer placed after the tool cards or inside Browser tabs.

Grant display-over-other-apps permission before using the widget. Auto-rotate also needs change-system-settings access. Drag floating buttons to move them; long-press a floating button or tap the ongoing notification to hide all tools. You can also toggle each tool directly in the app.

Package/application ID remains `com.floatplay.overlay` so existing installations and preferences are preserved. Min SDK: 30.

Build: `./gradlew.bat :app:assembleDebug :app:lintDebug`

Double-tapping the brightness dial (without dragging) toggles Android Extra Dim on or off independently of the dial position, preserving your configured Extra Dim intensity. Extra Dim needs Android 12+ and a one-time connected-computer grant: `adb shell pm grant com.floatplay.overlay android.permission.WRITE_SECURE_SETTINGS`. Without this optional grant, double-tapping prompts about the one-time setup while normal brightness controls continue working.

The brightness dial changes brightness only; it never switches Extra Dim, and the double tap (no drag) is the only way the dial toggles it. The dial moves along a perceptual (lightness) axis. Android only accepts integer brightness levels from apps (the `screen_brightness_float` setting is ignored), and on the Pixel 9 Pro level 1 to 2 is 2 to 10 nits, so the dim end would otherwise jump. Up to level 24 the dial rounds the hardware level up and trims it with a full-screen, untouchable black layer (alpha about 52% at the very bottom), so the output is continuous and the bottom of the dial is dimmer than the dimmest hardware level. The layer is removed when the dial is hidden, when automatic brightness takes over, or when the system level changes elsewhere.
