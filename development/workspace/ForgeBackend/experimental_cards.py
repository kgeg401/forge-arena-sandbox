"""Explicit local experimental admission; never changes verified card claims."""
from pathlib import Path
import hashlib
import json
import os


def load_experimental(path=None):
    from runtime_paths import ARENA_BUILD
    path=Path(path) if path else Path(os.environ.get('FORGE_ARENA_EXPERIMENTAL',str(Path(__file__).with_name(ARENA_BUILD['experimentalFile']))))
    if not path.exists():return dict(cards={},blockedCards={},enabled=False)
    value=json.loads(path.read_text(encoding='utf-8-sig'))
    if value.get('schema')!=1 or value.get('enabled') is not True:
        raise ValueError('Experimental card configuration must explicitly enable schema 1')
    from runtime_paths import DB,FORGE_SCRIPTS,SUPPORT_POLICY
    for label,source in [('sourceDatabaseSha256',DB),('sourceForgeScriptsSha256',FORGE_SCRIPTS),('policySha256',SUPPORT_POLICY)]:
        if hashlib.sha256(source.read_bytes()).hexdigest()!=value.get(label):
            raise ValueError('Experimental identities no longer match '+label)
    if not isinstance(value.get('cards'),dict) or not isinstance(value.get('blockedCards'),dict):
        raise ValueError('Invalid experimental card inventory')
    if value.get('sandboxCustomRules') or any(c.get('sandboxCustom') for c in value['cards'].values()):
        raise ValueError('Invented custom cards are disabled; use real Magic cards only')
    verified=set(json.loads(SUPPORT_POLICY.read_text())['verifiedNames'])
    if verified & value['cards'].keys():raise ValueError('Experimental inventory cannot overwrite verified cards')
    for name,card in value['cards'].items():
        if card.get('experimental') is not True or card.get('verified') is not False or card.get('token') is not False or card.get('admitted') is not True:
            raise ValueError('Experimental admission must retain its unverified status: '+name)
        if type(card.get('grpId')) is not int or card['grpId']<=0 or not card.get('forgeScriptSha256'):
            raise ValueError('Experimental card lacks native/source identity: '+name)
        if not isinstance(card.get('colorIdentity'),list) or not set(card['colorIdentity'])<=set('WUBRG'):
            raise ValueError('Invalid experimental color identity: '+name)
        if card.get('commanderAdmitted') and ('Legendary' not in card.get('supertypes',[]) or not {'Creature','Planeswalker'} & set(card.get('types',[]))):
            raise ValueError('Experimental Brawl commander requires an original legendary creature or planeswalker: '+name)
    return value


# A card-level prompt is safe only for a single, unchained spell with a
# known targeting rule. Forge still computes every legal target at runtime.
_CREATURE_TARGETS = {
    1010: 'Creature', 1033: 'Creature.nonBlack', 1051: 'Creature.withFlying',
    1125: 'Creature.powerGE4', 1320: 'Creature.MonoColor', 1777: 'Creature.powerLE3',
    2239: 'Creature.toughnessGE4', 2410: 'Creature.withoutFlying',
    2529: 'Creature.Black', 2591: 'Creature.nonArtifact', 5462: 'Creature.nonMerfolk',
    7046: 'Creature.nonAngel+nonDemon+nonDevil+nonDragon',
    7836: 'Creature.cmcGE3', 11146: 'Creature.totalPT_LE5',
}


def spell_target_prompt(prompt, script):
    """Only promote a verified creature instruction for its exact Forge root."""
    if prompt not in _CREATURE_TARGETS:
        return prompt
    lines = [line.strip() for line in script.splitlines() if line.strip()]
    roots = [line[2:] for line in lines if line.startswith('A:')]
    if len(roots) != 1 or any(not line.startswith(('Name:', 'Types:', 'ManaCost:', 'A:', 'AI:', 'Oracle:')) for line in lines):
        return 10
    params = {}
    for part in roots[0].split('|'):
        key, sep, value = part.strip().partition('$')
        if not sep or key in params or key not in ('SP', 'ValidTgts', 'SpellDescription', 'TgtPrompt',
                                                   'Origin', 'Destination', 'NumAtt', 'NumDef', 'IsCurse', 'NumDmg'):
            return 10
        params[key] = value.strip()
    if params.get('SP') not in ('Destroy', 'ChangeZone', 'DealDamage', 'Pump'):
        return 10
    if params.get('ValidTgts') != _CREATURE_TARGETS[prompt] or params.get('Origin', 'Battlefield') != 'Battlefield':
        return 10
    return prompt


def effective_choice_fields(card, fields):
    """Old overlays explicitly wrote 'Choose targets' over validated prompts."""
    prompt = card.get('targetPromptId')
    if prompt not in _CREATURE_TARGETS or fields.get('targetPromptId', 10) != 10:
        return fields
    bindings = fields.get('abilityBindings', card.get('abilityBindings', {}))
    if (card.get('types') not in (['Instant'], ['Sorcery']) or not card.get('abilityId')
            or card.get('abilityIds') != [card['abilityId']]
            or any(k in card or k in fields for k in ('modalBinding', 'genericChoiceBinding'))
            or any(bindings.get(k) for k in ('activated', 'descriptions', 'trigger', 'triggerDescriptions'))):
        return dict(fields, targetPromptId=10)
    return dict(fields, targetPromptId=prompt)


def apply_human_choices(manifest,overlay):
    """Apply presentation-only bindings to the same pinned experimental runtime.

    This enables original human payment/choice paths, not verified admissions.
    The private overlay is generated locally from both owned installations.
    """
    if not isinstance(overlay,dict) or overlay.get('schema')!=1 or overlay.get('enabled') is not True:
        raise ValueError('Human choice bindings must explicitly enable schema 1')
    for key in ('sourceDatabaseSha256','sourceForgeScriptsSha256'):
        if overlay.get(key)!=manifest.get(key):raise ValueError('Human choice bindings no longer match '+key)
    overrides=overlay.get('cardOverrides');objects=overlay.get('presentationObjects')
    if not isinstance(overrides,dict) or not isinstance(objects,dict):raise ValueError('Missing human choice binding inventory')
    allowed={'abilityBindings','modalBinding','targetPromptId','genericChoiceBinding'}
    for name,value in overrides.items():
        original=manifest['cards'].get(name)
        if not original or original.get('grpId')!=value.get('grpId') or original.get('forgeScriptSha256')!=value.get('forgeScriptSha256'):
            raise ValueError('Human choice binding identity drift: '+name)
        if not isinstance(value.get('fields'),dict) or not set(value['fields'])<=allowed:
            raise ValueError('Human choice bindings cannot change card admission or characteristics: '+name)
    def has_source_card(name,seen=None):
        if name in manifest['cards']:return True
        seen=set() if seen is None else seen
        if name in seen:return False
        seen.add(name);face=objects.get(name)
        return bool(isinstance(face,dict) and face.get('facePresentation') is True and has_source_card(face.get('parentName'),seen))
    for name,value in objects.items():
        if name in manifest['cards'] or value.get('admitted') is not False or not any(value.get(k) is True for k in ('token','facePresentation','emblemPresentation')):
            raise ValueError('Only additional presentation objects may be supplied: '+name)
        if type(value.get('grpId')) is not int or value['grpId']<=0:raise ValueError('Missing original presentation identity: '+name)
        # A transforming planeswalker's emblem can name its back face, which
        # is added in this same overlay. Require an acyclic face chain ending
        # at an existing card, and validate it before making any mutations.
        if (value.get('facePresentation') or value.get('emblemPresentation')) and not has_source_card(value.get('parentName')):
            raise ValueError('Presentation object lacks its original source card: '+name)
    for key in ('keywordAbilityIds','typeEnumIds','cardNameIds'):
        if not isinstance(overlay.get(key),dict):raise ValueError('Missing owned human choice dictionary: '+key)
    for name,value in overrides.items():
        card=manifest['cards'][name]
        card.update(effective_choice_fields(card, value['fields']))
    manifest['cards'].update(objects)
    for key in ('keywordAbilityIds','typeEnumIds','cardNameIds'):manifest[key]=overlay[key]
    manifest['humanChoiceBindingProvenance']=overlay.get('provenance',{})
    manifest['fullHumanChoices']=True
    return manifest


def merge_manifest(manifest,experimental=None):
    experimental=experimental if experimental is not None else load_experimental()
    if not experimental.get('enabled'):return manifest
    if set(manifest['cards']) & set(experimental['cards']):
        raise ValueError('Experimental cards cannot overwrite existing native mappings')
    manifest['cards'].update(experimental['cards'])
    manifest['experimentalAdmission']=True
    manifest['experimentalNames']=sorted(experimental['cards'])
    manifest['experimentalStatus']='User-enabled unverified cards; runtime fidelity gaps still stop unsupported behavior'
    manifest['experimentalBlockedCards']=experimental['blockedCards']
    if 'paperExtension' in experimental:
        if experimental['paperExtension'].get('schema')!=1:raise ValueError('Unknown paper extension schema')
        manifest['paperExtension']=experimental['paperExtension']
    if 'humanChoices' in experimental:apply_human_choices(manifest,experimental['humanChoices'])
    return manifest
