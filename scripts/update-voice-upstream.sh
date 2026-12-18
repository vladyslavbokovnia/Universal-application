#!/usr/bin/env bash
# Refresh the voice engine sources from an upstream omalauncher release.
# The UI/relay adapter remains local; protocol, ASR and TTS implementations are upstream.
set -euo pipefail

TAG="${1:?usage: scripts/update-voice-upstream.sh vX.Y.Z}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
API="https://api.github.com/repos/SimonSchubert/omalauncher"
SHA="$(curl -fsSL "$API/commits/$TAG" | python3 -c 'import json,sys; print(json.load(sys.stdin)["sha"])')"
RAW="https://raw.githubusercontent.com/SimonSchubert/omalauncher/$SHA"

while IFS='|' read -r src dst; do
  mkdir -p "$(dirname "$dst")"
  curl -fsSL --retry 3 "$RAW/$src" -o "$dst"
done <<'FILES'
app/src/main/kotlin/dev/omalauncher/voice/AgentLink.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/AgentLink.kt
app/src/main/kotlin/dev/omalauncher/voice/Speech.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/Speech.kt
app/src/main/kotlin/dev/omalauncher/voice/Speaker.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/Speaker.kt
app/src/main/kotlin/dev/omalauncher/voice/Parakeet.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/Parakeet.kt
app/src/main/kotlin/dev/omalauncher/voice/SherpaVoice.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/SherpaVoice.kt
app/src/main/kotlin/dev/omalauncher/voice/ModelFiles.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/ModelFiles.kt
app/src/main/kotlin/dev/omalauncher/voice/ParakeetModel.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/ParakeetModel.kt
app/src/main/kotlin/dev/omalauncher/voice/SupertonicModel.kt|dep-voice/src/main/kotlin/dev/omalauncher/voice/SupertonicModel.kt
FILES

python3 - <<'PY'
from pathlib import Path
p = Path("dep-voice/src/main/kotlin/dev/omalauncher/voice/ModelFiles.kt")
s = p.read_text()
old = "File(context.noBackupFilesDir, folder)"
new = 'File(context.noBackupFilesDir, "voice/$folder")'
if old in s:
    s = s.replace(old, new)
elif new not in s:
    raise SystemExit("ModelFiles storage path changed upstream; review required")
p.write_text(s)

# The dependency APK is loaded with DexClassLoader, not installed as a separate Android package.
# Keep upstream Voice sources independent of the host app's generated R resources.
speech = Path("dep-voice/src/main/kotlin/dev/omalauncher/voice/Speech.kt")
s = speech.read_text()
replacements = {
    "import androidx.annotation.StringRes\\n": "",
    "context.getString(R.string.prompt_speech_no_recognizer)": '"На устройстве нет доступного распознавания речи."',
    "context.getString(R.string.prompt_speech_refused)": '"Речь не распознана."',
    "fail(code, R.string.prompt_speech_failed)": 'fail(code, "Не удалось распознать речь")',
    "fail(code, R.string.prompt_speech_not_downloaded)": 'fail(code, "Языковой пакет распознавания не загружен")',
    "fail(code, R.string.prompt_speech_language)": 'fail(code, "Этот язык не поддерживается распознаванием речи")',
    "fail(code, R.string.prompt_speech_mic_permission)": 'fail(code, "Нет разрешения на микрофон")',
    "fail(code, R.string.prompt_speech_network)": 'fail(code, "Ошибка сети распознавания речи")',
    "@StringRes message: Int,": "message: String,",
    "context.getString(message, code)": '"$message (код $code)"',
}
for old, new in replacements.items():
    if old not in s:
        raise SystemExit("Speech resource adapter no longer matches upstream: " + old)
    s = s.replace(old, new)
if "R.string.prompt_speech_" in s:
    raise SystemExit("Unadapted Speech R.string reference remains")
speech.write_text(s)

models = Path("dep-voice/src/main/kotlin/dev/omalauncher/voice/ModelFiles.kt")
s = models.read_text()
model_replacements = {
    "context.getString(R.string.voice_parakeet_space, size(context, missing))":
        '"Недостаточно свободного места для модели Parakeet: ${size(context, missing)}"',
    "context.getString(R.string.voice_parakeet_damaged)":
        '"Файлы модели Parakeet повреждены или неполные."',
}
for old, new in model_replacements.items():
    if old not in s:
        raise SystemExit("ModelFiles resource adapter no longer matches upstream: " + old)
    s = s.replace(old, new)
if "R.string.voice_parakeet_" in s:
    raise SystemExit("Unadapted ModelFiles R.string reference remains")
models.write_text(s)

# Keep the agent selector and relay's installed-agent filter aligned with upstream VOICE_LINKS.
import re
agentlink = Path("dep-voice/src/main/kotlin/dev/omalauncher/voice/AgentLink.kt").read_text()
agents = re.findall(r'^\\s*"([^"]+)"\\s+to\\s+', agentlink, re.M)
if not agents:
    raise SystemExit("Could not extract VOICE_LINKS agent keys from upstream AgentLink.kt")
default_agent = "kiro-cli" if "kiro-cli" in agents else agents[0]
default_index = agents.index(default_agent)

module = Path("modules/VoiceModule.java")
s = module.read_text()
decl = "    private static final String[] AGENTS = {\\n        " + ", ".join('"' + a + '"' for a in agents) + "\\n    };"
s, count = re.subn(r'    private static final String\\[\\] AGENTS = \\{.*?\\};', decl, s, count=1, flags=re.S)
if count != 1:
    raise SystemExit("Could not update VoiceModule AGENTS list")
s = s.replace('private String currentAgent = "kiro-cli";', 'private String currentAgent = "' + default_agent + '";')
s = s.replace('prefs.getString("agent", "kiro-cli")', 'prefs.getString("agent", "' + default_agent + '")')
s = s.replace('currentAgent == null ? "kiro-cli" : currentAgent', 'currentAgent == null ? "' + default_agent + '" : currentAgent')
s = s.replace('prefs.getInt("agentIndex", 10)', 'prefs.getInt("agentIndex", ' + str(default_index) + ')')
s = s.replace('prefs == null ? 10 :', 'prefs == null ? ' + str(default_index) + ' :')
s = s.replace('prefs.getInt(key, 10)', 'prefs.getInt(key, ' + str(default_index) + ')')
module.write_text(s)

relay = Path("linux/voice-relay.py")
s = relay.read_text()
tuple_text = "VOICE_AGENTS = (\\n    " + ", ".join('"' + a + '"' for a in agents) + "\\n)"
s, count = re.subn(r'VOICE_AGENTS = \\(.*?\\)', tuple_text, s, count=1, flags=re.S)
if count != 1:
    raise SystemExit("Could not update relay VOICE_AGENTS list")
relay.write_text(s)
PY

curl -fsSL --retry 3 "$RAW/app/src/main/res/values/strings_files.xml" -o /tmp/voice-strings-files.xml
curl -fsSL --retry 3 "$RAW/app/src/main/res/values/strings_voice.xml" -o /tmp/voice-strings-voice.xml
python3 - <<'PY'
import xml.etree.ElementTree as ET
from pathlib import Path
wanted = {
    "prompt_speech_no_recognizer", "prompt_speech_refused", "prompt_speech_failed",
    "prompt_speech_not_downloaded", "prompt_speech_language", "prompt_speech_mic_permission",
    "prompt_speech_network", "voice_parakeet_space", "voice_parakeet_damaged",
}
found = {}
for name in ("/tmp/voice-strings-files.xml", "/tmp/voice-strings-voice.xml"):
    root = ET.parse(name).getroot()
    for item in root.findall("string"):
        if item.attrib.get("name") in wanted:
            found[item.attrib["name"]] = item
missing = wanted - found.keys()
if missing:
    raise SystemExit("Missing upstream Voice strings: " + ", ".join(sorted(missing)))
root = ET.Element("resources")
for key in sorted(wanted):
    root.append(found[key])
ET.indent(root, space="    ")
Path("dep-voice/src/main/res/values/strings.xml").write_text(
    '<?xml version="1.0" encoding="utf-8"?>\n' + ET.tostring(root, encoding="unicode") + "\n"
)
PY

SHERPA_TAG="$(curl -fsSL "$RAW/scripts/fetch-sherpa.sh" | sed -n 's/^SHERPA_TAG=//p' | head -n1)"
[ -n "$SHERPA_TAG" ] || { echo "Could not read SHERPA_TAG from upstream" >&2; exit 1; }
SHERPA_VERSION="${SHERPA_TAG#v}"
ASSET="sherpa-onnx-static-link-onnxruntime-${SHERPA_VERSION}.aar"
DIGEST="$(curl -fsSL "https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/$SHERPA_TAG" | python3 -c 'import json,sys; j=json.load(sys.stdin); print(next((a.get("digest","") for a in j.get("assets",[]) if a.get("name")==sys.argv[1]), ""))' "$ASSET")"
case "$DIGEST" in sha256:*) DIGEST="${DIGEST#sha256:}";; *) echo "No SHA-256 digest for $ASSET" >&2; exit 1;; esac

printf '%s %s\n' "$TAG" "$SHA" > dep-voice/UPSTREAM_VERSION
printf '%s\n' "$SHERPA_VERSION" > dep-voice/SHERPA_VERSION
printf '%s\n' "$DIGEST" > dep-voice/SHERPA_SHA256
echo "Voice sources updated to $TAG ($SHA); sherpa-onnx $SHERPA_VERSION"
