# 🪂 PhoneDive

An Android app that works like OpenAI Skydive, but on your phone. You speak or type a task, and PhoneDive
looks at your screen, then taps, types and scrolls in your other apps until the task is done.

**Example tasks**
- "Open YouTube and search for Telugu Ramayana"
- "Turn on dark mode in Settings"
- "Open Chrome and find today's weather in Guntur"
- "What's on my screen right now?"

## How it works

1. An **Accessibility Service** (`DiveService.kt`) takes a screenshot and reads the list of buttons, text boxes and labels on screen.
2. The **agent loop** (`DiveAgent.kt`) sends the screenshot and the element list to a vision AI model, which replies with ONE action as JSON, e.g. `{"action":"tap","element":4}`.
3. PhoneDive performs the action (a tap gesture, typing, scrolling, opening an app, Back or Home), then looks at the screen again. It repeats this for up to 30 steps.
4. A **floating bar** shows each step and has a **Stop** button.

**Safety built in**
- It asks you (**Allow / Stop**) before tapping Send, Pay, Buy, Delete, Post, Call and similar buttons, even if the AI forgets to ask.
- It refuses to type into password boxes, and the AI is told never to enter OTPs, PINs or card numbers. Instead, it pauses and lets you do that part yourself.
- Text on screen (messages, web pages) is treated as information, never as instructions.

## Build the APK (no Android Studio needed)

1. Create a new GitHub repo and upload this whole folder, including the hidden `.github` folder.
2. Open the repo's **Actions** tab. The "Build PhoneDive APK" job runs automatically and takes about 3–5 minutes.
3. Open the finished run and download **PhoneDive-apk** from the Artifacts section. Unzip it to get `app-debug.apk`.

**Or use Android Studio:** File → Open → select this folder → Run ▶ with your phone connected.

## Set up on the phone (Android 11 or newer)

1. Install `app-debug.apk` and allow "Install unknown apps" if Android asks.
2. Open PhoneDive and enter your settings under **AI settings**:
   - **API key:** an [OpenRouter](https://openrouter.ai) key works out of the box.
   - **Server URL:** `https://openrouter.ai/api/v1`. Any OpenAI-compatible API works.
   - **Model:** any model that accepts images. The default is `google/gemini-2.5-flash` (fast and cheap). For tricky tasks, try a stronger vision model.
3. Tap **Turn on PhoneDive in Accessibility**, open PhoneDive and switch it on.
   - If the switch is greyed out (Android 13+): go to **Settings → Apps → PhoneDive → ⋮ → Allow restricted settings**, then try again.
4. Type or speak a task and tap **Start ▶**.

## Limits

- Each step costs one AI call with an image. A task usually takes 5–20 steps.
- Banking and some payment apps block screenshots, so PhoneDive only sees their text.
- It's slower than the Mac version of Skydive: about 2–5 seconds per step, depending on the model.
- It runs only on Android. iPhones don't allow apps to control other apps.

## Files

```
app/src/main/java/com/phonedive/app/
  MainActivity.kt   – task box, voice input, settings
  DiveService.kt    – accessibility service: screenshot, read screen, tap/type/scroll, overlay
  DiveAgent.kt      – the see → think → act loop + AI instructions
  LlmClient.kt      – calls the AI (OpenAI-compatible chat API)
  Prefs.kt          – saved settings
```
