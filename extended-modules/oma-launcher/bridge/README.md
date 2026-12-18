# Universal Bridge

Isolated integration layer between OMA and Universal Application.

Responsibilities:
- Discover the host version and supported bridge API.
- Expose only explicitly granted host services.
- Reuse the Universal Linux environment only through a stable host API; do not silently create a second PRoot/Debian installation.
- Keep USB access behind explicit capability and permission checks.
- Fail closed if the host or bridge API is unavailable.

Do not patch upstream OMA files. Prefer a separately packaged Android component and explicit IPC (bound service, provider, or documented intents) over reflection into private OMA classes.

Status: scaffold only; no runtime bridge is wired yet.
