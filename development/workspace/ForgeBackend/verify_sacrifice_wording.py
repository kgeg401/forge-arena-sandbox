"""Check the source-only wording bridge without running the binding generator."""
import ast
import html
from pathlib import Path
import re
import unicodedata

source = Path(__file__).with_name('build_human_choice_bindings.py')
function = next(n for n in ast.parse(source.read_text()).body
                if isinstance(n, ast.FunctionDef) and n.name == 'normalized')
scope = dict(html=html, re=re, unicodedata=unicodedata)
exec(compile(ast.Module(body=[function], type_ignores=[]), str(source), 'exec'), scope)
normalize = scope['normalized']
for kind in ('creature', 'nontoken creature', 'creature token', 'planeswalker'):
    old = f'Each opponent sacrifices a {kind}.'
    assert normalize(old, 'Card') == normalize(old[:-1] + ' of their choice.', 'Card')
assert normalize('Each player sacrifices a creature.', 'Rankle') != normalize(
    'Each player sacrifices an artifact.', 'Rankle')
assert 'of their choice' in normalize(
    'Each player puts a card of their choice into their hand.', 'Card')
print('PASS six sacrifice wording contracts; gameplay covered by native mode tests')
