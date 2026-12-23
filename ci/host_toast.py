import pathlib, re

def closing(s, i):
    depth, q = 1, None
    while depth:
        ch = s[i]
        if q:
            if ch == '\\': i += 1
            elif ch == q: q = None
        elif ch in '"\'': q = ch
        elif ch == '(': depth += 1
        elif ch == ')': depth -= 1
        i += 1
    return i

def convert(s):
    n, pos = 0, 0
    head = re.compile(r'(?:android\.widget\.)?\bToast\s*\.\s*makeText\(')
    tail = re.compile(r'\s*\.show\(\)')
    while True:
        m = head.search(s, pos)
        if not m: return s, n
        end = closing(s, m.end())
        t = tail.match(s, end)
        if not t:
            pos = m.end(); continue
        new = 'im.manus.universalhost.HostToast.show(' + s[m.end():end]
        s = s[:m.start()] + new + s[t.end():]
        pos, n = m.start() + len(new), n + 1

def replace(path, old, new):
    s = path.read_text(encoding='utf-8')
    assert s.count(old) == 1, (path, old)
    path.write_text(s.replace(old, new), encoding='utf-8')

host = pathlib.Path('app/src/main/kotlin/im/manus/universalhost')
toggle = host / 'AccessibilityToggleActivity.kt'
skip = {host / 'HostToast.kt', toggle}
total = 0
for f in [*pathlib.Path('modules').glob('*.java'), *host.glob('*.kt')]:
    if f in skip: continue
    s, n = convert(f.read_text(encoding='utf-8'))
    if n:
        f.write_text(s, encoding='utf-8'); total += n
        print(f, n)
print('total', total)

# выключение собственной службы: её окно сразу исчезнет, поэтому тут остаётся системный Toast
replace(toggle, 'Toast.makeText(app, message, Toast.LENGTH_SHORT).show()',
    'if (!on && service.className == CoreAccessibilityService::class.java.name) {\n'
    '                    Toast.makeText(app, message, Toast.LENGTH_SHORT).show()\n'
    '                } else {\n'
    '                    HostToast.show(app, message, Toast.LENGTH_SHORT)\n'
    '                }')

main = host / 'MainActivity.kt'
replace(main, '        root.addView(bar, LinearLayout.LayoutParams(-1, dp(56)))\n',
    '        val toastPanel = HostToast.settingsPanel(this)\n'
    '        toastPanel.visibility = View.GONE\n'
    '        val toastButton = android.widget.TextView(this)\n'
    '        toastButton.text = "💬"\n'
    '        toastButton.textSize = 20f\n'
    '        toastButton.gravity = Gravity.CENTER\n'
    '        toastButton.alpha = 0.6f\n'
    '        toastButton.contentDescription = "Настройки уведомлений"\n'
    '        toastButton.setOnClickListener {\n'
    '            toastPanel.visibility = if (toastPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE\n'
    '        }\n'
    '        updBox.addView(toastButton, LinearLayout.LayoutParams(dp(48), dp(56)))\n'
    '        root.addView(bar, LinearLayout.LayoutParams(-1, dp(56)))\n'
    '        root.addView(toastPanel, LinearLayout.LayoutParams(-1, dp(56)))\n')
