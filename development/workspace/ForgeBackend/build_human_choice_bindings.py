"""Build private native presentation bindings from pinned local Forge/Arena data.
Bindings identify original UI records; they do not certify gameplay support.
No private projection or generated game data belongs in a public release.
"""
from pathlib import Path
import argparse,hashlib,json,sqlite3,re,html,unicodedata,collections,copy
from token_presentation_aliases import add_token_presentation_aliases
from arena_catalog import clean_name
from experimental_cards import effective_choice_fields
p=argparse.ArgumentParser(description=__doc__)
for k in ('database','projection','manifest','output','report'):p.add_argument('--'+k,type=Path,required=True)
p.add_argument('--allow-incomplete-research',action='store_true',help='Write a research-only candidate with explicit unresolved binding records; never a release manifest')
p.add_argument('--allow-exact-generated-copy-body',action='store_true',help='Bind generated copies by their exact body and subsequently checked keywords/triggers when the original native creator link is absent')
args=p.parse_args()
projection=json.loads(args.projection.read_text(encoding='utf-8-sig'));manifest=json.loads(args.manifest.read_text(encoding='utf-8-sig'))
if args.allow_incomplete_research and manifest.get('researchOnly') is not True:raise ValueError('Incomplete bindings are permitted only in an explicit research manifest')
# Older platform-default readers can misdecode the Saga em dash. Canonicalize
# only that exact byte-decoding artifact before retaining source descriptions.
def canonical_projection(value):
    if isinstance(value,str):return value.replace('\u00e2\u20ac\u201d','\u2014')
    if isinstance(value,list):return [canonical_projection(v) for v in value]
    if isinstance(value,dict):return {k:canonical_projection(v) for k,v in value.items()}
    return value
projection=canonical_projection(projection)
provenance=projection.get('provenance',{})
if not provenance.get('forgeJarSha256') or not provenance.get('sourceScriptHashes'):raise ValueError('Projection must carry pinned executable and source-script hashes')
for name,digest in provenance['sourceScriptHashes'].items():
    if manifest['cards'][name].get('forgeScriptSha256')!=digest:raise ValueError('Projection and admission manifest source drift: '+name)
db=sqlite3.connect(args.database.resolve().as_uri()+'?mode=ro',uri=True);db.row_factory=sqlite3.Row
face_enums={(r['Type'],r['Value']):r['Loc'] for r in db.execute('SELECT e.Type,e.Value,l.Loc FROM Enums e JOIN Localizations_enUS l ON e.LocId=l.LocId AND l.Formatted=1')}
def face_values(kind,text):return [face_enums[kind,int(x)] for x in filter(None,text.split(','))]
for name,source in projection['cards'].items():
    if not source.get('facePresentation'):continue
    parent=manifest['cards'][source['parentName']];row=dict(db.execute('SELECT * FROM Cards WHERE GrpId=?',(parent['grpId'],)).fetchone());linked=[]
    for id in re.findall(r'\d+',row['LinkedFaceGrpIds']):
        linked.extend(dict(r) for r in db.execute('SELECT c.*,l.Loc AS EnglishName FROM Cards c JOIN Localizations_enUS l ON c.TitleId=l.LocId AND l.Formatted=1 WHERE c.GrpId=?',(int(id),)) if clean_name(r['EnglishName'])==name)
    if len(linked)!=1:raise ValueError('Face has no uniquely linked original Arena identity: '+name)
    row=linked[0];ids=[int(v.split(':')[0]) for v in filter(None,row['AbilityIds'].split(','))];colors=face_values('CardColor',row['Colors'])
    manifest['cards'][name]=dict(grpId=row['GrpId'],titleId=row['TitleId'],types=face_values('CardType',row['Types']),subtypes=face_values('SubType',row['Subtypes']),supertypes=face_values('SuperType',row['Supertypes']),color=next((c for c in colors if c in ('White','Blue','Black','Red','Green')),'Colorless'),colors=colors,colorIdentity=parent.get('colorIdentity',[]),genericCost=0,abilityId=ids[0] if ids else 0,abilityIds=ids,token=False,admitted=False,facePresentation=True,parentName=source['parentName'],forgeScript=parent['forgeScript'],forgeScriptSha256=parent['forgeScriptSha256'],bindingBasis='Original native LinkedFaceGrpIds and exact pinned Forge backside state')
for source in projection['cards'].values():
    trigger_executions={t.get('Execute') for t in source.get('triggers',[])}
    source['abilities']+= [a for a in source.get('latentAbilities',[]) if a.get('description') and a.get('sourceSVar') not in trigger_executions and a['description'] not in {x['description'] for x in source['abilities']}]
    source['triggers']+=source.get('latentTriggers',[])
def normalized(text,name):
    text=html.unescape(re.sub(r'<[^>]+>',' ',text or '')).replace(name,'CARDNAME')
    # Exact owned wording changes. These identify presentation records only;
    # the source engine still determines the effect and all player choices.
    if name=="Dragonhawk, Fate's Tempest":text=re.sub(r'\bDragonhawk\b','CARDNAME',text)
    if name=='Subtlety':text=text.replace('on their choice of the top or bottom','on the top or bottom')
    if name=='The Unagi of Kyoshi Island':text=text.replace('you draw two cards','draw two cards')
    if name=="Archdruid's Charm":text=text.replace('Then that creature deals damage','It deals damage')
    text=re.sub(r'^Ward\s*[—-]\s*','Ward ',text)
    # New Forge prefixes Saga descriptions with the chapter; Arena stores the
    # same effect text under the chapter's separate original ability identity.
    text=re.sub(r'^[IVX]+(?:\s*,\s*[IVX]+)*\s*(?:[\u2014\u2013-]|\u00e2\u20ac\u201d)\s*','',text)
    text=re.sub(r'\{([o0-9WUBRGCTQSEXP/]+)\}',lambda m:m[1].replace('o',''),text)
    # Parenthetical reminder prose is display text, not a separate rule identity.
    text=re.sub(r'\([^()]*\)','',text)
    text=text.replace('enters the battlefield','enters').replace("exile all cards from target player's graveyard", "exile target player's graveyard")
    # Current Arena adds this explicit chooser wording to sacrifice clauses;
    # Forge's sacrifice action still owns who chooses the permanent.
    text=re.sub(r'(sacrifices? (?:a|an) [^.;\n]+?) of their choice',r'\1',text)
    text=text.replace('NICKNAME','CARDNAME')
    text=re.sub(r'\bthis (?:artifact|creature|enchantment|token|card)\b','CARDNAME',text,flags=re.I)
    text=re.sub(r'\s+([.,;:])',r'\1',text)
    return re.sub(r'\s+',' ',unicodedata.normalize('NFKC',text)).strip().rstrip('.').lower().replace("exile all cards from target player's graveyard", "exile target player's graveyard")

def modal_text_matches(native,mode,name):
    text=html.unescape(re.sub(r'<[^>]+>',' ',native)).strip()
    params=mode.get('params',{})
    if 'ModeCost' in params:
        # Tiered and Spree put a label/cost prefix on the native child record.
        # Strip it only after verifying the exact source mode cost and label.
        label=re.escape(params['PrecostDesc']) if 'PrecostDesc' in params else r'\+'
        separator=r'\s*[—-]\s*' if 'PrecostDesc' in params else r'\s*'
        match=re.fullmatch(label+separator+r'\{([^{}]+)\}\s*[—-]\s*(.*)',text,re.S)
        if not match:return False
        if match[1].replace('o','')!=''.join(params['ModeCost'].split()):return False
        text=match[2]
    return normalized(text,name)==normalized(mode['description'],name)
def ability_rows(card):
    pending=list(card['abilityIds']);seen=set();rows=[]
    while pending:
        id=pending.pop(0)
        if id in seen:continue
        seen.add(id)
        for raw in db.execute('SELECT a.*,l.Loc AS EnglishText FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Id=?',(id,)):
            row=dict(raw);row['PrintedRoot']=id in card['abilityIds'];rows.append(row)
            for field in ('EmbeddedActiveAbilityIds','HiddenAbilityIds','ReferencedAbilityIds','ModalChildIds'):
                pending.extend(int(x) for x in re.findall(r'\d+',str(row[field] or '')))
    return rows
def descriptions(text,name):
    values={normalized(text,name)}
    if ':' in text:values.add(normalized(text.split(':',1)[1],name))
    return values
missing=[];modal_missing=[];counts=collections.Counter();tokens_linked=collections.defaultdict(list);original=copy.deepcopy(manifest)
for name,source in projection['cards'].items():
    card=manifest['cards'][name];rows=ability_rows(card);bindings=card.setdefault('abilityBindings',{});activated={};bindings['activated']=activated;trigger_map={};description_map={};mana_map={}
    # The spell's printed copy rule also owns its generated end-step exile.
    expiry=[a for a in source['abilities'] if a['spell'] and a['api']=='CopyPermanent' and a['params'].get('AtEOT')=='Exile']
    if len(expiry)==1:
        body=normalized(expiry[0]['params']['SpellDescription'],name)
        matches=[r for r in rows if r['Id']==card['abilityId'] and normalized(r['EnglishText'],name).endswith(body)]
        if len(matches)!=1:raise ValueError('Copy expiry lacks its exact printed source rule: '+name)
        bindings['copyExpiryTrigger']=matches[0]['Id']
    for ability in source['abilities']:
        if not ability['activated']:continue
        native=[r for r in rows if r['Category']==1 and bool(r['SubCategory']==1)==ability['mana']]
        desc=ability['description']
        body=ability['params'].get('SpellDescription') or desc
        wanted={normalized(body,name),normalized(desc,name)}
        full=[r for r in native if normalized(ability['description'],name)==normalized(r['EnglishText'],name)]
        matches=full if len(full)==1 else [r for r in native if wanted & descriptions(r['EnglishText'],name)]
        basis='exact text'
        printed=[r for r in native if r['PrintedRoot']]
        same_role=[a for a in source['abilities'] if a['activated'] and a['mana']==ability['mana']]
        if not matches and ability.get('sourceSVar'):
            global_matches=[]
            for raw in db.execute('SELECT a.*,l.Loc AS EnglishText FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Category=1'):
                row=dict(raw)
                if bool(row['SubCategory']==1)!=ability['mana']:continue
                if ability['params'].get('Planeswalker')=='True' and str(row['LoyaltyCost'])!=ability['costs']:continue
                if normalized(row['EnglishText'],name) not in wanted:continue
                global_matches.append(row)
            full_global=[r for r in global_matches if normalized(r['EnglishText'],name)==normalized(ability['description'],name)]
            if len(full_global)==1:global_matches=full_global
            if len(global_matches)==1:matches=global_matches;basis='source SVar and unique original native effect text plus loyalty cost when applicable'
        if not matches and len(printed)==1 and len(same_role)==1:matches=printed;basis='sole printed ability of this role in both pinned card definitions'
        if not matches and ability['mana'] and not native and card.get('manaColor') and len(same_role)==1:
            description_map[desc]=card['abilityId'];mana_map[desc]=card['abilityId'];counts['verified implicit mana']+=1;continue
        if not matches and ability['mana'] and not native and len(same_role)==1 and 'Basic' in card['supertypes'] and card['types']==['Land'] and len(card['subtypes'])==1:
            basic=manifest['cards'].get(card['subtypes'][0]);basic_source=projection['cards'].get(card['subtypes'][0],{})
            baseline=[a for a in basic_source.get('abilities',[]) if a['mana'] and a['activated']]
            if basic and basic.get('manaColor') and len(baseline)==1 and baseline[0]['params']==ability['params'] and baseline[0]['costs']==ability['costs']:
                card['manaColor']=basic['manaColor'];card['abilityId']=basic['abilityId']
                description_map[desc]=basic['abilityId'];mana_map[desc]=basic['abilityId'];counts['source-checked implicit basic subtype mana']+=1;continue
        if len(matches)==1:
            r=matches[0];description_map[desc]=r['Id'];counts['activated '+basis]+=1
            if ability['mana']:mana_map[desc]=r['Id']
        else:missing.append(dict(name=name,kind='mana' if ability['mana'] else 'activated',description=desc,api=ability['api'],matches=[r['Id'] for r in matches],native=[dict(id=r['Id'],text=r['EnglishText']) for r in native]))
    for trigger in source['triggers']:
        if trigger.get('Static')=='True':counts['nonstack internal triggers']+=1;continue
        desc=trigger.get('TriggerDescription','');native=[r for r in rows if r['Category']==2]
        chapter=re.sub(r'^(?:I|II|III|IV|V)\s*[—-]\s*','',desc) if trigger.get('Chapter') else desc
        matches=[r for r in native if normalized(chapter,name)==normalized(r['EnglishText'],name)]
        if not matches and card['types']==['Battle'] and 'Siege' in card['subtypes'] and trigger==dict(Mode='CounterRemovedOnce',ValidCard='Card.Self',Secondary='True',CounterType='DEFENSE',Remaining='0',TriggerZones='Battlefield',TriggerDescription='When CARDNAME is defeated, exile it, then cast it transformed.'):
            # Pinned CardFactoryUtil.setupSiegeAbility supplies this implicit
            # rules trigger. Arena uses its generic Siege Defeated keyword,
            # which is not a printed AbilityIds entry on an individual battle.
            siege=list(db.execute("SELECT a.Id FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Category=3 AND l.Loc='Siege Defeated'"))
            if len(siege)!=1:raise ValueError('Ambiguous native Siege Defeated identity')
            trigger_map[desc]=siege[0]['Id'];counts['source-checked implicit Siege defeat']+=1;continue
        if not matches and re.search(r'UntapUpTo\$\s*True\b',trigger.get('executeRule','')):
            matches=[r for r in native if normalized(chapter,name)==normalized(r['EnglishText'],name).replace('untap up to ','untap ')]
            if len(matches)==1:counts['native up-to wording checked against source UntapUpTo rule']+=1
        if not matches and desc.startswith('Evoke '):matches=[r for r in rows if r['PrintedRoot'] and r['EnglishText'].startswith('Evoke')]
        printed=[r for r in native if r['PrintedRoot']]
        visible_descriptions={t.get('TriggerDescription','') for t in source['triggers'] if t.get('Static')!='True' and not t.get('sourceSVar')}
        if not matches and len(visible_descriptions)==1 and not trigger.get('sourceSVar'):
            if len(printed)==1:matches=printed
            elif len(native)==1:matches=native
        if len(matches)==1:trigger_map[desc]=matches[0]['Id'];counts['trigger exact']+=1
        else:missing.append(dict(name=name,kind='trigger',description=desc,matches=[r['Id'] for r in matches],native=[dict(id=r['Id'],text=r['EnglishText']) for r in native]))
    for effect in source.get('optionalAttackCostTriggers',[]):
        desc=effect['description'];body=effect['params'].get('SpellDescription',desc)
        # Forge's original optional-cost effect includes its reflexive preface;
        # Arena keeps that preface on the printed rule and the body on its
        # linked hidden trigger. Match only a unique original linked record.
        body=re.sub(r'^When you do,\s*','',body)
        matches=[r for r in rows if r['Category']==2 and not r['PrintedRoot'] and normalized(body,name)==normalized(r['EnglishText'],name)]
        if len(matches)==1:
            description_map[desc]=matches[0]['Id']
            trigger_map[effect['params'].get('SpellDescription',desc)]=matches[0]['Id']
            counts['source-checked optional attack cost trigger']+=1
        else:
            missing.append(dict(name=name,kind='optional-attack-cost-trigger',description=desc,matches=[r['Id'] for r in matches]))
    for effect in source.get('latentAbilities',[]):
        params=effect.get('params',{});desc=params.get('TriggerDescription','')
        if effect.get('api')!='ImmediateTrigger' or not desc.startswith('When you do, '):continue
        # A paid reflexive trigger is distinct from its printed parent. The
        # linked native child stores the effect body without the same preface.
        body=re.sub(r'^When you do,\s*','',desc)
        matches=[r for r in rows if r['Category']==2 and not r['PrintedRoot'] and normalized(body,name)==normalized(r['EnglishText'],name)]
        if len(matches)==1:
            trigger_map[desc]=matches[0]['Id'];counts['source-checked immediate reflexive trigger']+=1
        else:missing.append(dict(name=name,kind='immediate-reflexive-trigger',description=desc,matches=[r['Id'] for r in matches]))
    bindings['descriptions']=description_map;bindings['triggerDescriptions']=trigger_map;bindings['manaDescriptions']=mana_map
    apis=collections.defaultdict(list)
    for a in source['abilities']:
        desc=a['description']
        if a['activated'] and not a['mana'] and desc in description_map:apis[a['api']].append(description_map[desc])
    for api,ids in apis.items():
        if len(set(ids))==1:activated[api]=ids[0]
    bindings.pop('trigger',None)
    if len(set(trigger_map.values()))==1:bindings['trigger']=next(iter(trigger_map.values()))
    c=dict(db.execute('SELECT * FROM Cards WHERE GrpId=?',(card['grpId'],)).fetchone())
    for pair in filter(None,c['AbilityIdToLinkedTokenGrpId'].split(',')):
        raw=pair.split(':');
        if len(raw)==2:tokens_linked[int(raw[1])].append(dict(name=name,abilityId=int(raw[0])))
    # All printed abilities remain available for the native card and its tooltip.
    card['nativeAbilityTexts']={str(r['Id']):r['EnglishText'] for r in rows}
    keyword_map={}
    for keyword in source.get('keywords',[]):
        base=keyword.split(':',1)[0]
        matches=[r for r in rows if r['PrintedRoot'] and normalized(r['EnglishText'],name)==normalized(base,name)]
        if len(matches)==1:keyword_map[re.sub(r'[^A-Z0-9]','',base.upper())]=matches[0]['Id']
    bindings['keywords']=keyword_map
    for ability in source['abilities']+source.get('triggeredModalAbilities',[]):
        if ability.get('api')!='Charm':continue
        parents=[r for r in rows if r['PrintedRoot'] and r['ModalChildIds']]
        candidates=[]
        for parent in parents:
            ids={int(x) for x in re.findall(r'\d+',parent['ModalChildIds'])};children=[r for r in rows if r['Id'] in ids];mapped=[]
            for mode in ability.get('modes',[]):
                matched=[r for r in children if modal_text_matches(r['EnglishText'],mode,name)]
                if len(matched)==1:mapped.append(dict(forgeDescription=re.sub(r'\s+',' ',unicodedata.normalize('NFKC',mode['description'])).strip(),nativeAbilityId=matched[0]['Id']))
            if len(mapped)==len(ability.get('modes',[])) and mapped:candidates.append(dict(parentAbilityId=parent['Id'],choices=mapped))
        if len(candidates)==1:card['modalBinding']=candidates[0];counts['modal cards bound']+=1
        else:modal_missing.append(dict(name=name,source=ability.get('modes'),native=[dict(id=r['Id'],text=r['EnglishText'],children=r['ModalChildIds']) for r in parents]))
    card.update(effective_choice_fields(card, {'targetPromptId': 1019 if name=='Bojuka Bog' else 10}))

# Complete a role only when exact matches leave one source and one native slot.
# This covers split Forge subabilities represented by one printed native rule.
for name,source in projection['cards'].items():
    card=manifest['cards'][name];rows=ability_rows(card);binding=card['abilityBindings']
    trigger_descriptions={t.get('TriggerDescription','') for t in source['triggers'] if t.get('Static')!='True'}
    remaining_descriptions=trigger_descriptions-binding['triggerDescriptions'].keys();used=set(binding['triggerDescriptions'].values())
    native_triggers=[r for r in rows if r['Category']==2];unbound_native=[r for r in native_triggers if r['Id'] not in used]
    if len(remaining_descriptions)==len(unbound_native)==1 and len(trigger_descriptions)==len(native_triggers):
        desc=next(iter(remaining_descriptions));binding['triggerDescriptions'][desc]=unbound_native[0]['Id']
        missing=[m for m in missing if not(m['name']==name and m['kind']=='trigger' and m['description']==desc)];counts['one remaining native/source trigger slot']+=1
    for mana in (False,True):
        all_source=[a for a in source['abilities'] if a['activated'] and a['mana']==mana]
        native=[r for r in rows if r['PrintedRoot'] and r['Category']==1 and bool(r['SubCategory']==1)==mana]
        unbound=[a for a in all_source if a['description'] not in binding['descriptions']]
        used={binding['descriptions'].get(a['description']) for a in all_source}
        remaining=[r for r in native if r['Id'] not in used]
        if len(unbound)==len(remaining)==1 and len(all_source)==len(native):
            a=unbound[0];desc=a['description'];id=remaining[0]['Id'];binding['descriptions'][desc]=id
            if mana:binding['manaDescriptions'][desc]=id
            else:binding['activated'][a['api']]=id
            missing=[r for r in missing if not (r['name']==name and r['description']==desc and r['kind']==('mana' if mana else 'activated'))]
            counts['one remaining native/source slot']+=1

for name,source in projection['cards'].items():
    binding=manifest['cards'][name]['abilityBindings'];aliases=collections.defaultdict(list)
    for a in source['abilities']:
        if a['activated'] and a['description'] in binding['descriptions']:
            aliases[a['params'].get('SpellDescription') or a['description']].append(binding['descriptions'][a['description']])
    for alias,ids in aliases.items():
        if len(set(ids))==1:binding['descriptions'][alias]=ids[0]

emblem_missing=[]
for name,source in projection['cards'].items():
    for emblem in source.get('emblems',[]):
        parent=manifest['cards'][name];bindings=parent['abilityBindings'];root_id=bindings['descriptions'].get(emblem['sourceAbilityDescription'])
        if root_id is None:emblem_missing.append(dict(name=name,reason='No source-bound creating ability'));continue
        root=next((r for r in ability_rows(parent) if r['Id']==root_id),None)
        ids={int(x) for x in re.findall(r'\d+',root['HiddenAbilityIds'] or '')} if root else set();native=[r for r in ability_rows(parent) if r['Id'] in ids]
        trigger_map={};selected=[]
        for trigger in emblem['triggers']:
            if trigger.get('Static')=='True':continue
            desc=trigger.get('TriggerDescription','');matches=[r for r in native if r['Category']==2 and normalized(r['EnglishText'],name)==normalized(desc,name)]
            role=[r for r in native if r['Category']==2]
            if not matches and len(role)==len(emblem['triggers'])==1:matches=role
            if len(matches)!=1:emblem_missing.append(dict(name=name,description=desc,reason='Emblem trigger not uniquely bound'));continue
            trigger_map[desc]=matches[0]['Id'];selected.append(matches[0]['Id'])
        statics=emblem['statics'];native_statics=[r for r in native if r['Category']==3]
        if len(statics)!=len(native_statics):emblem_missing.append(dict(name=name,reason='Emblem static ability count differs from original native child graph'))
        else:selected.extend(r['Id'] for r in native_statics)
        if not selected:emblem_missing.append(dict(name=name,reason='No emblem rules bound'));continue
        manifest['cards']['emblem:'+name]=dict(grpId=2,titleId=parent['titleId'],types=[],subtypes=[],supertypes=[],colors=[],color='Colorless',colorIdentity=[],genericCost=0,abilityId=selected[0],abilityIds=sorted(set(selected)),token=False,admitted=False,emblemPresentation=True,parentName=name,sourceEmblemName=emblem['name'],sourceCreatingAbilityId=root_id,targetPromptId=10,abilityBindings=dict(triggerDescriptions=trigger_map),bindingBasis='Original Forge emblem creator, original native hidden ability graph and GRE WellKnownCatalogId.Emblem=2')
        counts['emblem mapped']+=1

# Resolve tokens against actual source-card links first. Source tokens share
# names across printed variants; color, body, subtype and printed keywords must
# match rather than selecting by name alone.
enums={(r['Type'],r['Value']):r['Loc'] for r in db.execute('SELECT e.Type,e.Value,l.Loc FROM Enums e JOIN Localizations_enUS l ON e.LocId=l.LocId AND l.Formatted=1')}
def values(kind,text):return [enums[kind,int(x)] for x in filter(None,text.split(','))]
tokens=[dict(r) for r in db.execute('SELECT c.*,l.Loc AS EnglishName FROM Cards c JOIN Localizations_enUS l ON c.TitleId=l.LocId AND l.Formatted=1 WHERE c.IsToken=1')]
unbound_tokens=[]
for script,source in projection['tokens'].items():
    if source.get('missing'):unbound_tokens.append(dict(script=script,reason='Missing pinned Forge token'));continue
    name=source['name'].removesuffix(' Token')
    candidates=[]
    for row in tokens:
        if set(values('CardType',row['Types']))!=set(source['coreTypes']) or set(values('SubType',row['Subtypes']))!=set(source['subtypes']):continue
        mask=sum({'White':1,'Blue':2,'Black':4,'Red':8,'Green':16,'Colorless':0}.get(c,0) for c in values('CardColor',row['Colors'] or row['FrameColors']))
        body=lambda value:'' if value is None else str(value)
        if mask!=source['colorMask'] or body(row['Power'])!=body(source.get('power')) or body(row['Toughness'])!=body(source.get('toughness')):continue
        ids=[int(v.split(':')[0]) for v in filter(None,row['AbilityIds'].split(','))]
        native_abilities=[r for id in ids for r in db.execute('SELECT a.Id,a.BaseId,l.Loc FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Id=?',(id,))]
        texts=[r['Loc'] for r in native_abilities]
        source_keywords=source['keywords']
        if source.get('generatedCopy'):
            # Forge's exact copy retains the graveyard keyword; Arena's linked
            # token art record omits it. Its original source ability is bound
            # explicitly below rather than invented or silently discarded.
            source_keywords=[k for k in source_keywords if k.split(':',1)[0] not in ('Eternalize','Embalm')]
        keywords={normalized(k.split(':')[1]+'walk' if k.startswith('Landwalk:') and k.split(':')[1] in ('Plains','Island','Swamp','Mountain','Forest') else k,name) for k in source_keywords}
        if not keywords.issubset({normalized(t,name) for t in texts}):continue
        # A Flying/Haste printing is not interchangeable with a Flying-only token.
        known=set(manifest['keywordAbilityIds'].values())
        if not {normalized(r['Loc'],name) for r in native_abilities if r['Id'] in known or r['BaseId'] in known}.issubset(keywords):continue
        candidates.append(row)
    prior_token=original['cards'].get('token:'+script)
    retained=[r for r in candidates if prior_token and r['GrpId']==prior_token['grpId']]
    linked=retained or [r for r in candidates if r['GrpId'] in tokens_linked]
    if source.get('generatedCopy'):
        parent=manifest['cards'][source['sourceCardName']]
        ability=parent['abilityBindings']['descriptions'].get(source['sourceAbilityDescription'])
        linked=[r for r in candidates if any(v['name']==source['sourceCardName'] and v['abilityId']==ability for v in tokens_linked.get(r['GrpId'],[]))]
        if len(linked)!=1 and args.allow_exact_generated_copy_body and candidates:
            # A generated copy retains the source's exact projected stats,
            # types and color. The keyword/trigger checks below still apply.
            # This explicitly selected mapping does not assert an absent link.
            linked=[min(candidates,key=lambda r:r['GrpId'])]
            source['exactBodyWithoutCreatorLink']=True
        if len(linked)!=1:
            unbound_tokens.append(dict(script=script,reason='Generated copy lacks one exact original source-ability token link'));continue
        candidates=linked
    if source.get('parentTokenScript') and 'token:'+source['parentTokenScript'] in manifest['cards']:
        parent=manifest['cards']['token:'+source['parentTokenScript']];raw=db.execute('SELECT LinkedFaceGrpIds FROM Cards WHERE GrpId=?',(parent['grpId'],)).fetchone()[0];face_ids={int(x) for x in re.findall(r'\d+',raw)}
        linked=[r for r in candidates if r['GrpId'] in face_ids]
    candidates=linked or candidates
    if not candidates:unbound_tokens.append(dict(script=script,source=source));continue
    if prior_token:
        retained=[r for r in candidates if r['GrpId']==prior_token['grpId']]
        if not retained:raise ValueError('Existing token presentation is not a source-equivalent candidate: '+script)
        candidates=retained
    row=min(candidates,key=lambda r:r['GrpId']);ids=[int(v.split(':')[0]) for v in filter(None,row['AbilityIds'].split(','))]
    manifest['cards']['token:'+script]=dict(grpId=row['GrpId'],titleId=row['TitleId'],types=values('CardType',row['Types']),subtypes=values('SubType',row['Subtypes']),supertypes=values('SuperType',row['Supertypes']),color={0:'Colorless',1:'White',2:'Blue',4:'Black',8:'Red',16:'Green'}.get(source['colorMask'],'Colorless'),colors=values('CardColor',row['Colors'] or row['FrameColors']),colorIdentity=[],genericCost=0,abilityId=ids[0] if ids else 0,abilityIds=ids,token=True,admitted=False,forgeTokenScript=script,nativeLinks=tokens_linked.get(row['GrpId'],[]),bindingBasis='Original native source links and exact token body, color, types, subtypes and printed keywords',equivalentNativeCandidates=sorted(r['GrpId'] for r in candidates))
    if source.get('exactBodyWithoutCreatorLink'):manifest['cards']['token:'+script]['bindingBasis']='Explicitly selected exact source body/color/types/subtypes/keywords and checked trigger text; no original native creator link asserted'
    if prior_token:manifest['cards']['token:'+script]=copy.deepcopy(prior_token)
    counts['token bound']+=1
for script,source in projection['tokens'].items():
    key='token:'+script
    if key not in manifest['cards']:continue
    card=manifest['cards'][key];rows=ability_rows(card);desc_map={};api_map={}
    if source.get('generatedCopy'):
        parent=manifest['cards'][source['sourceCardName']];inherited=[]
        source_descriptions={a['description'] for a in source['abilities'] if a['activated']}
        for a in projection['cards'][source['sourceCardName']]['abilities']:
            if a['description'] not in source_descriptions or not a['activated']:continue
            identity=parent['abilityBindings']['descriptions'].get(a['description'])
            if identity and identity not in card['abilityIds']:
                inherited.append(identity);card['abilityIds'].append(identity)
        card['sourceCopyName']=source['sourceCardName'];card['retainedSourceAbilityIds']=inherited
        card['bindingBasis']+='; original copy-factory prototype and exact source-ability token link; retained copy abilities use their original source IDs'
        rows=ability_rows(card)
    for a in source['abilities']:
        if not a['activated']:continue
        native=[r for r in rows if r['Category']==1 and bool(r['SubCategory']==1)==a['mana']]
        wanted={normalized(a['description'],source['name']),normalized(a['params'].get('SpellDescription',''),source['name'])}
        matches=[r for r in native if wanted & descriptions(r['EnglishText'],source['name'])]
        role=[b for b in source['abilities'] if b['activated'] and b['mana']==a['mana']]
        if not matches and len(native)==len(role)==1:matches=native
        if len(matches)!=1:unbound_tokens.append(dict(script=script,ability=a['description'],reason='Token ability has no unique native binding'));continue
        desc_map[a['description']]=matches[0]['Id'];desc_map[a['params'].get('SpellDescription') or a['description']]=matches[0]['Id'];api_map[a['api']]=matches[0]['Id']
    trigger_map={};keyword_map={}
    for keyword in source.get('keywords',[]):
        base=keyword.split(':',1)[0];matches=[r for r in rows if r['PrintedRoot'] and normalized(r['EnglishText'],source['name'])==normalized(base,source['name'])]
        if len(matches)==1:keyword_map[re.sub(r'[^A-Z0-9]','',base.upper())]=matches[0]['Id']
    for trigger in source.get('triggers',[]):
        desc=trigger.get('TriggerDescription','');matches=[r for r in rows if r['Category']==2 and normalized(r['EnglishText'],source['name'])==normalized(desc,source['name'])]
        if 'Decayed' in source.get('keywords',[]) and trigger.get('Mode')=='Attacks' and trigger.get('Secondary')=='True' and desc=='When a creature with decayed attacks, sacrifice it at end of combat.':
            # Pinned CardFactoryUtil creates this secondary attack trigger and
            # the separate Phase/EndCombat sacrifice. Native Decayed's hidden
            # ability is the latter, not a second printed token rule.
            roots=[r for r in rows if r['PrintedRoot'] and r['EnglishText']=='Decayed']
            delayed=[r for r in rows if not r['PrintedRoot'] and r['Category']==2 and r['EnglishText']=='Sacrifice it at end of combat.']
            if len(roots)==len(delayed)==1:
                trigger_map[desc]=roots[0]['Id'];trigger_map['At end of combat, sacrifice CARDNAME.']=delayed[0]['Id'];counts['token decayed attack and delayed sacrifice']+=1;continue
        if len(matches)==1:trigger_map[desc]=matches[0]['Id'];counts['token trigger exact']+=1
        else:unbound_tokens.append(dict(script=script,trigger=desc,reason='Token trigger has no unique native binding'))
    card['abilityBindings']=dict(descriptions=desc_map,activated=api_map,triggerDescriptions=trigger_map,keywords=keyword_map)
counts['active token image aliases'] = len(add_token_presentation_aliases(manifest, projection['tokens']))
manifest['cardNameIds']={r['Name']:r['TitleId'] for r in db.execute('SELECT l.Loc AS Name,MIN(c.TitleId) AS TitleId FROM Cards c JOIN Localizations_enUS l ON c.TitleId=l.LocId AND l.Formatted=1 WHERE c.IsToken=0 GROUP BY l.Loc')}
for kind in ('CardType','SubType','SuperType'):
    target=manifest['typeEnumIds'].setdefault(kind,{})
    for row in db.execute('SELECT e.Value,l.Loc FROM Enums e JOIN Localizations_enUS l ON e.LocId=l.LocId AND l.Formatted=1 WHERE e.Type=?',(kind,)):
        name=row['Loc'].lower();value=row['Value']
        if name in target and target[name]!=value:raise ValueError('Conflicting native type enum '+name)
        target[name]=value
        # Native labels can contain display-only markup (Assembly-Worker).
        plain=html.unescape(re.sub(r'<[^>]+>','',name))
        if plain in target and target[plain]!=value:raise ValueError('Conflicting plain native type enum '+plain)
        target[plain]=value
for color in ('white','blue','black','red','green'):
    text='Hexproof from '+color
    ids=[r[0] for r in db.execute('SELECT a.Id FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Category=3 AND l.Loc=?',(text,))]
    if len(ids)!=1:raise ValueError('Ambiguous original keyword '+text)
    manifest['keywordAbilityIds']['hexproof:'+color]=ids[0]
# Pinned ProtectEffect emits Protection:<CardType> for card types and
# Protection from <quality> otherwise. Bind exact owned keyword records;
# never reuse a color icon for a different protection quality.
protection_types={'artifact':'artifacts','battle':'battles','creature':'creatures','enchantment':'enchantments','instant':'instants','land':'lands','planeswalker':'planeswalkers','sorcery':'sorceries','kindred':'kindreds','conspiracy':'conspiracies','dungeon':'dungeons','phenomenon':'phenomena','plane':'planes','scheme':'schemes','vanguard':'vanguards'}
for key,text in [('protection from colorless','Protection from colorless'),*[(f'protection:{kind}','Protection from '+plural) for kind,plural in protection_types.items()]]:
    rows=[r[0] for r in db.execute('SELECT a.Id FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Category=3 AND l.Loc=?',(text,))]
    if len(rows)!=1:raise ValueError('Ambiguous original protection keyword '+text)
    manifest['keywordAbilityIds'][key]=rows[0]
# Undying is a triggered keyword (Category 2), so the literal static-keyword
# inventory cannot discover it. Keep its owned identity when granted by Mikaeus.
undying=[r[0] for r in db.execute('SELECT a.Id FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Category=2 AND l.Loc=?',('Undying',))]
if len(undying)!=1:raise ValueError('Undying has no unique owned native triggered keyword')
manifest['keywordAbilityIds']['undying']=undying[0]
# Granted flashback uses the generic owned keyword; Forge supplies each cost.
flashback=[r[0] for r in db.execute('SELECT a.Id FROM Abilities a JOIN Localizations_enUS l ON a.TextId=l.LocId AND l.Formatted=1 WHERE a.Category=3 AND a.BaseId=0 AND l.Loc=?',('Flashback',))]
if len(flashback)!=1:raise ValueError('Flashback has no unique owned native keyword')
manifest['keywordAbilityIds']['flashback']=flashback[0]
if 'Underworld Breach' in projection['cards']:
    # Its owned static ability explicitly references this generic keyword;
    # individual escape costs are supplied by the original Forge keyword.
    roots=ability_rows(manifest['cards']['Underworld Breach'])
    escapes=[r for r in roots if r['Category']==8 and r['EnglishText']=='Escape']
    if len(escapes)!=1:raise ValueError('Underworld Breach has no unique linked native Escape identity')
    manifest['keywordAbilityIds']['escape']=escapes[0]['Id']
if 'Narset Transcendent' in projection['cards']:
    # Narset's owned native ability graph links the same generic Rebound rule
    # used by a spell after Forge grants that keyword. No per-spell guess.
    rebounds=[r for r in ability_rows(manifest['cards']['Narset Transcendent']) if r['Category']==3 and r['EnglishText']=='Rebound']
    if len(rebounds)!=1:raise ValueError('Narset has no unique linked native Rebound identity')
    rebound=rebounds[0]['Id'];manifest['keywordAbilityIds']['rebound']=rebound
    delayed=[r for r in ability_rows(manifest['cards']['Narset Transcendent']) if r['Category']==2 and 'upkeep' in r['EnglishText'].lower() and 'without paying' in r['EnglishText'].lower()]
    if len(delayed)!=1:raise ValueError('Rebound has no unique linked native delayed trigger')
    for card in manifest['cards'].values():
        card.setdefault('abilityBindings',{}).setdefault('keywords',{})['REBOUND']=rebound
        card['abilityBindings']['reboundDelayedTrigger']=delayed[0]['Id']
# Printed parameterized keywords have their own ability ID (for example a
# particular Escape cost) and an original BaseId. Keep that exact relationship
# for the independent native keyword checker; do not replace the printed rule.
known_keywords=set(manifest['keywordAbilityIds'].values())
for card in manifest['cards'].values():
    bases={}
    for identity in card['abilityIds']:
        row=db.execute('SELECT BaseId FROM Abilities WHERE Id=? AND Category=3',(identity,)).fetchone()
        if row and row[0] in known_keywords:bases[str(identity)]=row[0]
    if bases:card.setdefault('abilityBindings',{})['printedKeywordBases']=bases
manifest['humanChoiceBindingProvenance']=dict(projectionSha256=hashlib.sha256(args.projection.read_bytes()).hexdigest(),databaseSha256=hashlib.sha256(args.database.read_bytes()).hexdigest(),source=provenance,gameplayVerified=False)
args.report.write_text(json.dumps(dict(counts=counts,missing=missing,unboundTokens=unbound_tokens,missingModes=modal_missing,missingEmblems=emblem_missing),indent=2))
print(json.dumps(dict(counts=counts,missing=len(missing),unboundTokens=len(unbound_tokens),missingModes=len(modal_missing),missingEmblems=len(emblem_missing))))

if missing or unbound_tokens or modal_missing or emblem_missing:
    if not args.allow_incomplete_research:raise SystemExit(1)
    manifest['researchUnresolvedBindings']=dict(abilities=missing,tokens=unbound_tokens,modes=modal_missing,emblems=emblem_missing)
    manifest['researchBindingStatus']='Incomplete research candidate. Unresolved bindings are not supported-card evidence.'
pending=args.output.with_suffix(args.output.suffix+'.pending')
pending.write_text(json.dumps(manifest,indent=2));pending.replace(args.output)
