"""Reads a uiautomator dump (ui.xml). list: everything with text; find X: the centre of the element that says X."""
import re, sys, xml.etree.ElementTree as E
try: nodes = list(E.parse('ui.xml').iter('node'))
except Exception as e: sys.exit(f'no dump: {e}')
def box(n): return [int(v) for v in re.findall(r'\d+', n.get('bounds'))]
for n in nodes:
    t = n.get('text') or n.get('content-desc'); b = box(n)
    if sys.argv[1] == 'list':
        if t or 'eek' in n.get('class') or n.get('clickable') == 'true': print('UI', b, n.get('class').split('.')[-1], n.get('resource-id').split('/')[-1], '|', t)
    elif t and sys.argv[2] in t: print((b[0] + b[2]) // 2, (b[1] + b[3]) // 2); break
