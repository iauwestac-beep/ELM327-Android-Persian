import json, os, re, xml.etree.ElementTree as ET
from pathlib import Path
from openai import OpenAI

ROOT = Path(__file__).resolve().parent
SRC = ROOT / 'app/src/main/res/values/strings.xml'
OUT = ROOT / 'app/src/main/res/values-fa/strings.xml'
MODEL = 'gpt-5-mini'

# Android resource text is translated only when it is user-visible.
# Names, format placeholders, escaped newlines, and non-translatable arrays are preserved.
def text_of(el):
    return ''.join(el.itertext()) if el is not None else ''

def placeholders(s):
    return re.findall(r'%(?:\\d+\\$)?[sdfox]|%[sdfox]|%n', s)

def is_translatable(el):
    return el.tag in ('string', 'plurals') and el.attrib.get('translatable', 'true') != 'false'

def extract_items(root):
    items = []
    for el in root:
        if is_translatable(el):
            if el.tag == 'string':
                items.append({'key': el.attrib['name'], 'kind': 'string', 'text': text_of(el)})
            else:
                for item in el.findall('item'):
                    items.append({'key': el.attrib['name'] + ':' + item.attrib['quantity'], 'kind': 'plural', 'text': text_of(item)})
    return items

def translate_batch(client, batch):
    prompt = {
        'task': 'Translate Android UI strings from English to natural Persian (Farsi).',
        'rules': [
            'Return a JSON object with exactly one translations array.',
            'Each entry must have the same key and one translated text.',
            'Preserve every printf placeholder exactly, including %s, %1$s, %d, %1$d, and escaped \\n.',
            'Preserve technical identifiers, DTC/OBD/ELM327/VIN/API/ECU names, symbols, and units.',
            'Do not translate values that are clearly codes or statuses unless they are user-facing words.',
            'Use clear, concise Persian suitable for an Android car diagnostics app.',
            'Do not add explanations or markdown.'
        ],
        'items': batch,
    }
    resp = client.chat.completions.create(
        model=MODEL,
        messages=[
            {'role': 'system', 'content': 'You are a professional software localization translator. Output valid JSON only.'},
            {'role': 'user', 'content': json.dumps(prompt, ensure_ascii=False)},
        ],
        response_format={'type': 'json_object'},
        max_completion_tokens=12000,
    )
    data = json.loads(resp.choices[0].message.content)
    result = {x['key']: x['text'] for x in data['translations']}
    expected = {x['key']: x['text'] for x in batch}
    if set(result) != set(expected):
        raise RuntimeError('Translation batch keys do not match input')
    for key, original in expected.items():
        if placeholders(original) != placeholders(result[key]):
            raise RuntimeError(f'Placeholder mismatch for {key}: {placeholders(original)} -> {placeholders(result[key])}')
    return result

def esc(s):
    return (s.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
             .replace('"', '&quot;').replace("'", "\\'"))

client = OpenAI()
tree = ET.parse(SRC)
root = tree.getroot()
items = extract_items(root)
translations = {}
for i in range(0, len(items), 24):
    batch = items[i:i+24]
    print(f'Translating {i+1}-{i+len(batch)} of {len(items)}', flush=True)
    translations.update(translate_batch(client, batch))

OUT.parent.mkdir(parents=True, exist_ok=True)
with OUT.open('w', encoding='utf-8') as f:
    f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n')
    f.write('    <!-- Persian localization. English remains the default fallback. -->\n')
    for el in root:
        if el.tag == 'string':
            name = el.attrib['name']
            if el.attrib.get('translatable', 'true') == 'false':
                f.write(f'    <string name="{name}" translatable="false">{esc(text_of(el))}</string>\n')
            else:
                f.write(f'    <string name="{name}">{esc(translations[name])}</string>\n')
        elif el.tag == 'plurals':
            f.write(f'    <plurals name="{el.attrib["name"]}">\n')
            for item in el.findall('item'):
                key = el.attrib['name'] + ':' + item.attrib['quantity']
                f.write(f'        <item quantity="{item.attrib["quantity"]}">{esc(translations[key])}</item>\n')
            f.write('    </plurals>\n')
        elif el.tag == 'string-array':
            attrs = ' '.join(f'{k}="{v}"' for k, v in el.attrib.items())
            f.write(f'    <string-array {attrs}>\n')
            for item in el.findall('item'):
                f.write(f'        <item>{esc(text_of(item))}</item>\n')
            f.write('    </string-array>\n')
        else:
            # Preserve any future resource nodes conservatively.
            f.write(ET.tostring(el, encoding='unicode'))
    f.write('</resources>\n')
print(f'Wrote {OUT} with {len(items)} translated entries')
