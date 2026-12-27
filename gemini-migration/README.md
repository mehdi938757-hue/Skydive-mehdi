# Gemini migration starter for Mobilerun Portal

This folder accompanies a minimal Gemini `generateContent` client added at:

`app/src/main/java/com/mobilerun/portal/skydive/GeminiApiClient.kt`

## Important architecture note

The current **Skydive** feature is not a generic LLM client. It uses all of the following:

- `ChatGptAccount.kt`: ChatGPT OAuth + token refresh.
- `Signaling.kt`: a private ChatGPT endpoint at `chatgpt.com/realtime/sd`.
- `SkydivePeer.kt`: WebRTC screen video, microphone audio, and a data channel.
- `SkydiveSession.kt`: ChatGPT-specific data-channel event and command protocol.
- `DeviceHands.kt`: executes the incoming device-control actions.

Changing only the OAuth token to a Gemini API key will **not** work. Gemini API keys cannot authenticate to the ChatGPT Skydive endpoint, and Gemini's Live API uses a different session/protocol. The original ChatGPT sign-in and Skydive implementation are therefore intentionally preserved in this starter rather than silently broken.

## What this starter adds

`GeminiApiClient` sends a text prompt and optionally a JPEG screenshot to Google's Gemini `generateContent` API and returns the generated text. It uses the `x-goog-api-key` header and does not log the key.

Example (call from a background/worker thread):

```kotlin
val client = GeminiApiClient(apiKey = userProvidedKey)
val answer = client.generate("Describe this screen and suggest the next action.", screenshotJpeg)
```

## What is still required for a full ChatGPT-free Gemini agent

1. Add a user-facing Gemini API-key field and encrypted storage (Android Keystore-backed).
2. Replace the Skydive sign-in card flow with a Gemini configuration/launch flow.
3. Implement a Gemini Live or request/response agent session for screen + microphone input.
4. Define a strict JSON action schema (tap, swipe, type, back, home, open app, wait) and validate every action.
5. Connect validated actions to `DeviceHands` / Portal accessibility actions, with user-visible confirmation for sensitive actions.
6. Add cancellation, reconnect, rate-limit handling, privacy controls, and tests.

Until those steps are implemented, this is a **Gemini API integration starter, not a completed ChatGPT-login replacement**. The normal Portal accessibility and automation features are unchanged.

## API key safety

Do not hard-code the key, commit it, or put it in source control. For a production build, store it with Android Keystore-backed encryption and allow the user to revoke/replace it. Gemini API usage may incur charges according to Google's current pricing and quotas.
