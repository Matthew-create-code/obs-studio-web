# OBS Studio (web + Android)

Fan-made recreation of the OBS Studio interface. Not affiliated with the OBS Project.

- Web / PWA: https://matthew-create-code.github.io/obs-studio-web/
- Android app (can record the whole phone screen): open the **Releases** page, download `obs-studio.apk` and install it.
  The APK is built automatically by GitHub Actions (see `.github/workflows/build-apk.yml`).

Google sign-in settings live in `config.js`. For the Android app add this redirect URI to the Google OAuth client:
`https://matthew-create-code.github.io/obs-studio-web/oauth.html`
