# OMA Voice extension

Isolated home for the Voice submodule. Never modify files under ../upstream/.

Requirements:
1. Preserve original OMA Voice behavior.
2. Keep Voice UI and runtime changes here.
3. Use a versioned adapter contract for OMA/OWL functionality; avoid private implementation coupling without compatibility handling.
4. Download large speech models on demand; do not embed them in the Universal host APK.
5. Keep the extension independently buildable and versioned.

Status: scaffold only; runtime adapter and Voice UI are not yet ported.
