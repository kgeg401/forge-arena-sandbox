"""Protocol/ownership regression fixtures; native gameplay is verified separately."""
import copy,json,os,sys,tempfile,time,uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
APP=Path(__file__).resolve().parent
if not (APP/'ForgeBackend').is_dir():APP=APP.parent
sys.path.insert(0,str(APP/'ForgeBackend'))
from client_service import Coordinator,NativeLifetime,RequestRejected,atomic,parse_local_deck,resumable_prompt,service_lock

# This checker uses authored baseline deck/protocol fixtures only. A public
# checkout includes a pinned experimental recipe, whose production loader must
# require owned game files. Keep that integration check separate from this test
# instead of weakening the loader or requiring game assets on the CI runner.
with patch('experimental_cards.load_experimental',return_value=dict(cards={},blockedCards={},enabled=False)):
    import deck_import

checks=[]
def check(label,condition):
    if not condition:raise AssertionError(label)
    checks.append(label)
def reject(label,operation):
    try:operation()
    except (ValueError,RuntimeError,OSError):check(label,True)
    else:raise AssertionError('Unexpected acceptance: '+label)
catalog={'1':dict(name='Plains'),'2':dict(name='Island'),'3':dict(name='Savannah Lions'),'4':dict(name='Isamaru, Hound of Konda'),'5':dict(name='Emry, Lurker of the Loch'),'6':dict(name='Liliana, Death Mage'),'7':dict(name='Savannah Lions')}
def deck(main,commander=None):return dict(id=str(uuid.uuid4()),name='Fixture deck',main=main,commander=commander or {},sideboard={},companion={})
practice=deck({'1':24,'3':16});brawl=deck({'1':98,'3':1},{'4':1})
check('Practice preserves the exact admitted name counts',parse_local_deck(practice,catalog,'SandboxPractice')['cards']==[dict(name='Plains',count=24),dict(name='Savannah Lions',count=16)])
check('Brawl retains the commander and 99 main cards',sum(c['count'] for c in parse_local_deck(brawl,catalog,'SandboxBrawl')['cards'])==99)
check('Four-player Commander independently enforces the Commander deck policy',parse_local_deck(brawl,catalog,'SandboxCommanderPod')['format']=='commander-40')
check('Ten-player Commander independently enforces the Commander deck policy',parse_local_deck(brawl,catalog,'SandboxCommanderTenPod')['format']=='commander-40')
reject('Ten-player pod rejects a deck without a commander',lambda:parse_local_deck(practice,catalog,'SandboxCommanderTenPod'))
reject('Commander pod rejects a deck without a commander',lambda:parse_local_deck(practice,catalog,'SandboxCommanderPod'))
reject('Practice cannot silently drop a commander',lambda:parse_local_deck(brawl,catalog,'SandboxPractice'))
reject('Unknown local queues are rejected',lambda:parse_local_deck(practice,catalog,'OnlineRanked'))
reject('Unknown saved printing IDs are rejected',lambda:parse_local_deck(deck({'999':60}),catalog,'SandboxPractice'))
reject('Boolean quantities cannot become card counts',lambda:parse_local_deck(deck({'1':True}),catalog,'SandboxPractice'))
reject('An unverified Arena card is rejected explicitly',lambda:parse_local_deck(deck({'1':59,'6':1}),catalog,'SandboxPractice'))
reject('Brawl singleton is checked across different saved printings',lambda:parse_local_deck(deck({'1':97,'3':1,'7':1},{'4':1}),catalog,'SandboxBrawl'))
reject('Brawl color identity is independently checked',lambda:parse_local_deck(deck({'1':97,'2':1,'3':1},{'4':1}),catalog,'SandboxBrawl'))
reject('Brawl requires the full 100-card deck',lambda:parse_local_deck(deck({'1':59},{'4':1}),catalog,'SandboxBrawl'))

class Engine:
    def __init__(self,pid):self.pid=pid;self.code=None;self.terminated=0
    def poll(self):return self.code
    def terminate(self):self.terminated+=1;self.code=-1
    def wait(self,timeout=None):self.code=0;return self.code

with tempfile.TemporaryDirectory(prefix='forge-coordinator-') as temp:
    root=Path(temp);lab=root/'native-lab';(lab/'local-profile').mkdir(parents=True)
    native=lab/'MTGA.exe';session=str(uuid.uuid4());pid=987654
    atomic(lab/'sandbox-lab.json',dict(schema=1,fixture=True))
    receipt=dict(pid=pid,executable=str(native),appContainer=True,capabilityCount=0,networkCapability=False)
    atomic(lab/'launch-receipt.json',receipt)
    atomic(lab/'deck-catalog.json',dict(schema=1,cards=[dict(grpId=int(k),**v) for k,v in catalog.items()]))
    atomic(lab/'local-profile/decks.json',dict(schema=1,revision=0,decks=[practice,brawl]));original=(lab/'local-profile/decks.json').read_bytes()
    app=root/'app';(app/'decks').mkdir(parents=True)
    (app/'decks/White-Lifegain.txt').write_text('Deck\n24 Plains\n36 Savannah Lions\n')
    (app/'decks/Brawl-Isamaru-Bot.txt').write_text('Commander\n1 Isamaru, Hound of Konda\nDeck\n98 Plains\n1 Savannah Lions\n')
    for name in ('Isamaru','Emry','Selvala'):
        (app/'decks'/('Commander-Pod-'+name+'.txt')).write_text('Commander\n1 Isamaru, Hound of Konda\nDeck\n98 Plains\n1 Savannah Lions\n')
    config=dict(privateRoot=str(root),javaHome=str(root/'java'))
    engines=[]
    def spawn(*args,**kwargs):e=Engine(800000+len(engines));engines.append(e);return e
    with patch('client_service.subprocess.Popen',side_effect=spawn),patch('client_service.subprocess.run',return_value=SimpleNamespace(stdout='')):
        c=Coordinator(config,app,session,pid)
        def request(action,**values):return dict(schema=1,session=session,id=str(uuid.uuid4()),action=action,**values)
        def submit(value):atomic(lab/'client-service.request.json',value);c.tick()
        first=request('start',queue='SandboxBrawl',deckId=brawl['id'],localDeck=dict(cards=[dict(name='Forbidden injected card',count=99)]))
        submit(first)
        check('A valid queue creates exactly one engine',len(engines)==1 and c.phase=='starting')
        scenario=json.loads((c.ipc/'scenario.json').read_text())
        check('The engine receives saved deck data rather than injected request cards',scenario['localDeck']['cards'][0]['name']=='Plains' and 'Forbidden' not in json.dumps(scenario))
        submit(first);check('A repeated request ID is idempotent',len(engines)==1 and c.request_id==first['id'])
        submit(request('start',queue='SandboxPractice',deckId=practice['id']))
        check('A duplicate start cannot cancel a pending game',len(engines)==1 and c.phase=='starting' and c.process.poll() is None and c.request_id==first['id'])
        submit(dict(request('cancel',matchRequestId=first['id']),session=str(uuid.uuid4())))
        check('A stale client session cannot stop the game',c.phase=='starting' and not (c.ipc/'stop.request').exists())
        atomic(c.ipc/'state.json',dict(session='fixture-engine-1',scenario='brawl-duel',decision=dict(kind='mulligan')));c.tick()
        check('Ready is published only after a matching engine exposes an input decision',c.phase=='ready' and json.loads(c.state_path.read_text())['engineSession']=='fixture-engine-1')
        submit(request('cancel',matchRequestId=str(uuid.uuid4())))
        check('A stale match ID cannot cancel a ready game',c.phase=='ready' and not (c.ipc/'stop.request').exists())
        submit(request('match-started',matchRequestId=first['id']));check('The native acknowledgment enters playing',c.phase=='playing')
        position=dict(session='fixture-engine-1',scenario='brawl-duel',canPass=True,prioritySeat=1,landsPlayed=4)
        atomic(c.ipc/'state.json',position)
        owner=c.process
        submit(request('suspend-live',matchRequestId=str(uuid.uuid4())))
        check('A stale match cannot suspend the current owner',c.phase=='playing')
        submit(request('suspend-live',matchRequestId=first['id']))
        check('Display suspension keeps the original engine and match alive',c.phase=='suspended' and c.process is owner and not (c.ipc/'stop.request').exists())
        (lab/'client-service.request.json').write_text('{',encoding='utf-8')
        c.tick()
        check('Malformed local input cannot stop a suspended match',c.phase=='suspended' and c.process is owner and not (c.ipc/'stop.request').exists())
        submit([])
        check('A non-object request cannot escape the coordinator while suspended',c.phase=='suspended' and c.process is owner and not (c.ipc/'stop.request').exists())
        resume_read_failure=request('resume-live',matchRequestId=first['id'])
        original_read=Path.read_bytes
        def blocked_snapshot(path):
            if path==c.ipc/'state.json':raise PermissionError('snapshot is temporarily locked')
            return original_read(path)
        with patch.object(Path,'read_bytes',blocked_snapshot):
            submit(resume_read_failure)
        check('A transient state read error leaves the position available to retry',
              c.phase=='suspended' and c.process is owner and c.last_snapshot['resumeAttempt']==resume_read_failure['id']
              and not (c.ipc/'stop.request').exists())
        atomic(c.ipc/'state.json',[])
        submit(request('resume-live',matchRequestId=first['id']))
        check('Invalid snapshot shape keeps the suspended engine alive',c.phase=='suspended' and c.process is owner and not (c.ipc/'stop.request').exists())
        atomic(c.ipc/'state.json',position)
        submit(request('start',queue='SandboxPractice',deckId=practice['id']))
        check('A suspended match cannot be replaced by a fresh start',c.phase=='suspended' and c.process is owner)
        atomic(c.ipc/'state.json',dict(position,landsPlayed=5))
        changed=request('resume-live',matchRequestId=first['id']);submit(changed)
        check('A changed position blocks reattachment without stopping Forge',c.phase=='suspended' and c.last_snapshot['resumeAttempt']==changed['id'] and c.process is owner and not (c.ipc/'stop.request').exists())
        atomic(c.ipc/'state.json',position)
        resume=request('resume-live',matchRequestId=first['id']);submit(resume)
        check('Resume reopens the same position without restarting Forge',c.phase=='ready' and c.process is owner and c.last_snapshot['engineSession']==position['session'] and bool(c.last_snapshot['liveResumeSha256']) and json.loads((c.ipc/'state.json').read_bytes())==position)
        submit(request('retry-live',matchRequestId=first['id'],resumeAttempt=str(uuid.uuid4())))
        check('Stale failed-reopen attempt cannot suspend the current attempt',c.phase=='ready' and c.process is owner)
        submit(request('retry-live',matchRequestId=first['id'],resumeAttempt=resume['id']))
        check('Failed board reopen returns to suspension without ending the match',c.phase=='suspended' and c.process is owner and not (c.ipc/'stop.request').exists())
        submit(request('resume-live',matchRequestId=first['id']))
        check('A second resume keeps the verified position and original engine',c.phase=='ready' and json.loads((c.ipc/'state.json').read_bytes())==position and c.process is owner)
        submit(request('match-started',matchRequestId=first['id']))
        check('The resumed board uses the existing match acknowledgment',c.phase=='playing')
        opening={**position,'canPass':False,'decision':dict(kind='mulligan',seat=1,token=str(uuid.uuid4()))}
        atomic(c.ipc/'state.json',opening)
        choice=dict(session=opening['session'],token=opening['decision']['token'],state=opening)
        atomic(c.ipc/'decision.json',dict(choice,token=str(uuid.uuid4())))
        submit(request('suspend-live',matchRequestId=first['id']))
        submit(request('resume-live',matchRequestId=first['id']))
        check('Mismatched opening decision keeps Forge suspended',c.phase=='suspended' and c.process is owner)
        atomic(c.ipc/'decision.json',choice)
        submit(request('resume-live',matchRequestId=first['id']))
        check('A verified local mulligan can reopen on the same original decision',c.phase=='ready' and c.process is owner and json.loads((c.ipc/'state.json').read_bytes())==opening)
        submit(request('match-started',matchRequestId=first['id']))
        payment=dict(type='confirm',context='life-payment',landEntryPayment=True,lifeAmount=2,
                     lifeBefore=20,lifeAfter=18,landName='Watery Grave',sourceForgeId=38)
        decision=dict(kind='choice',seat=1,token=str(uuid.uuid4()),choice=payment)
        offer={**position,'canPass':False,'decision':decision,'life':20,
               'hand':[dict(forgeId=38,name='Watery Grave',owner=1)]}
        prompt=dict(session=offer['session'],token=decision['token'],state=offer,parentRequestId='arena_'+uuid.uuid4().hex)
        atomic(c.ipc/'state.json',offer)
        atomic(c.ipc/'decision.json',prompt)
        submit(request('suspend-live',matchRequestId=first['id']))
        check('The live land prompt is eligible for suspension',c.phase=='suspended' and c.suspended_state)
        for label,change in [('stale token',dict(token=str(uuid.uuid4()))),('missing action',dict(parentRequestId=None)),
                             ('different engine',dict(session='unrelated')),('different position',dict(state=position))]:
            atomic(c.ipc/'decision.json',{**prompt,**change})
            submit(request('resume-live',matchRequestId=first['id']))
            check('Land prompt stays suspended on '+label,c.phase=='suspended' and c.process is owner)
        atomic(c.ipc/'decision.json',prompt)
        submit(request('resume-live',matchRequestId=first['id']))
        check('The same unanswered land prompt reopens without replaying the land',
              c.phase=='ready' and c.process is owner and json.loads((c.ipc/'decision.json').read_bytes())==prompt
              and json.loads((c.ipc/'state.json').read_bytes())==offer and not any((c.ipc/'requests').glob('*.json')))
        submit(request('match-started',matchRequestId=first['id']))
        for label,change in [('network match',dict(networkMatch=True)),('changed life',dict(life=19)),
                             ('absent land',dict(hand=[])),('ambiguous land',dict(hand=offer['hand']*2)),
                             ('wrong seat',dict(decision={**decision,'seat':2})),
                             ('other life payment',dict(decision={**decision,'choice':{**payment,'landEntryPayment':False}}))]:
            state={**offer,**change}
            check('Direct land recovery excludes '+label,
                  not resumable_prompt(state,{**prompt,'state':state},offer['session']))
        atomic(c.ipc/'state.json',position)
        pending_land='arena_'+uuid.uuid4().hex
        submit(request('suspend-live',matchRequestId=first['id'],pendingLand='../unrelated'))
        check('An invalid pending land path cannot enter suspension',c.phase=='playing' and c.process is owner)
        submit(request('suspend-live',matchRequestId=first['id'],pendingLand=pending_land))
        submit(request('resume-live',matchRequestId=first['id']))
        check('The old priority snapshot is not resumable while a known land reply is missing',
              c.phase=='suspended' and c.process is owner and c.suspended_land==pending_land)
        landed={**position,'landsPlayed':5}
        landing_reply=dict(id=pending_land,session=position['session'],accepted=True,state=landed)
        reply_path=c.ipc/'responses'/f'{pending_land}.json'
        reply_path.parent.mkdir(exist_ok=True)
        atomic(reply_path,landing_reply)
        submit(request('resume-live',matchRequestId=first['id']))
        check('A land reply alone cannot resume an older published position',c.phase=='suspended' and c.process is owner)
        atomic(c.ipc/'state.json',landed)
        atomic(reply_path,{**landing_reply,'session':str(uuid.uuid4())})
        submit(request('resume-live',matchRequestId=first['id']))
        check('An unrelated owner reply does not settle a pending land',c.phase=='suspended' and c.process is owner)
        atomic(reply_path,landing_reply)
        submit(request('resume-live',matchRequestId=first['id']))
        check('The exact accepted land reply and authoritative position can resume',
              c.phase=='ready' and c.process is owner and c.suspended_land is None)
        submit(request('match-started',matchRequestId=first['id']))
        submit(request('match-ended',matchRequestId=first['id']));check('Match end requests graceful shutdown',c.phase=='stopping' and (c.ipc/'stop.request').exists())
        engines[0].code=0;c.tick();check('Engine shutdown releases the coordinator for another game',c.phase=='idle' and c.process is None)
        second=request('start',queue='SandboxPractice',deckId=practice['id']);submit(second)
        check('A second match archives the first session evidence',len(engines)==2 and any(lab.glob('forge-ipc-evidence-*/state.json')))
        check('Old state cannot mark a newly queued match ready',c.phase=='starting' and not (c.ipc/'state.json').exists())
        submit(request('cancel',matchRequestId=second['id']));deadline=c.deadline
        submit(request('cancel',matchRequestId=second['id']));check('Repeated cancel cannot extend the shutdown deadline',c.deadline==deadline)
        engines[1].code=0;c.tick();check('Cancelled startup returns to a reusable state',c.phase=='cancelled')
        bad=request('start',queue='SandboxBrawl',deckId=practice['id']);submit(bad)
        check('Deck rejection reports the requesting match ID instead of stranding its UI',c.phase=='error' and c.request_id==bad['id'] and len(engines)==2)
        c.heartbeat_at=0;before=json.loads(c.state_path.read_text())['utc'];time.sleep(.002);c.tick()
        check('A fresh heartbeat is observable while idle/error',json.loads(c.state_path.read_text())['utc']!=before)
        check('All queue operations preserve the saved deck library byte for byte',(lab/'local-profile/decks.json').read_bytes()==original)
        pod_request=request('start',queue='SandboxCommanderPod',deckId=brawl['id']);submit(pod_request)
        pod=json.loads((c.ipc/'scenario.json').read_text())
        check('Pod resolves three dedicated deck files rather than cloning the duel opponent',
              len(pod['opponentDecks'])==3 and [Path(d['source']).name for d in pod['opponentDecks']]==['Commander-Pod-Isamaru.txt','Commander-Pod-Emry.txt','Commander-Pod-Selvala.txt'])
        check('All three independently parsed pod decks retain Commander format and full card count',
              all(d['format']=='commander-40' and sum(v['count'] for v in d['cards'])==99 for d in pod['opponentDecks']))
        submit(request('cancel',matchRequestId=pod_request['id']));engines[-1].code=0;c.tick()
        ten_request=request('start',queue='SandboxCommanderTenPod',deckId=brawl['id']);submit(ten_request)
        ten=json.loads((c.ipc/'scenario.json').read_text())
        check('Ten-player queue selects the real ten-player rules scenario',ten['scenario']=='commander-ten-pod')
        check('Ten-player queue independently reads nine complete saved opponent decks',
              len(ten['opponentDecks'])==9 and [Path(d['source']).name for d in ten['opponentDecks']]==['Commander-Pod-'+n+'.txt' for n in ('Isamaru','Emry','Selvala')*3]
              and all(d['format']=='commander-40' and sum(v['count'] for v in d['cards'])==99 for d in ten['opponentDecks']))
        submit(request('cancel',matchRequestId=ten_request['id']));engines[-1].code=0;c.tick()
        for queue,saved in [('SandboxHorde',practice),('SandboxHordeCommander',brawl)]:
            horde_request=request('start',queue=queue,deckId=saved['id']);submit(horde_request)
            horde=json.loads((c.ipc/'scenario.json').read_text())
            check(queue+' selects the actual Horde rules scenario',horde['scenario']=='zombie-horde')
            check(queue+' uses the saved player deck',horde['localDeck']['name']==saved['name'])
            check(queue+' cannot substitute an ordinary opponent deck','opponentDeck' not in horde and 'opponentDecks' not in horde)
            submit(request('cancel',matchRequestId=horde_request['id']));engines[-1].code=0;c.tick()
        for internet,code,failure,expected in [(True,0,False,'cancelled'),(True,1,False,'error'),(True,0,True,'error'),(False,0,False,'error')]:
            c.internet=internet;c.process=Engine(900000);c.process.code=code;c.phase='starting'
            (c.ipc/'stop.request').write_text('Room window closed')
            error=c.ipc/'engine-error.json';error.unlink(missing_ok=True)
            if failure:atomic(error,dict(reason='Actual worker failure'))
            c.tick(process_requests=False)
            check('Only clean internet cancellation avoids an engine error: '+str((internet,code,failure)),c.phase==expected)
        c.close()
        check('Closing an idle coordinator leaves no engine',c.phase=='closed' and c.process is None)
    receipt['capabilityCount']=1;atomic(lab/'launch-receipt.json',receipt)
    reject('A receipt with network capabilities is rejected before any engine starts',lambda:Coordinator(config,app,session,pid))
    with service_lock(lab/'lock-test',wait_seconds=0):
        reject('Only one coordinator can own an installation',lambda:service_lock(lab/'lock-test',wait_seconds=0).__enter__())
    with service_lock(lab/'lock-test',wait_seconds=0):check('The coordinator lock releases after shutdown',True)

life=NativeLifetime(os.getpid(),sys.executable)
try:check('A real kernel handle tracks the exact executable lifetime',life.alive())
finally:life.close()
reject('An unrelated executable cannot satisfy native ownership',lambda:NativeLifetime(os.getpid(),Path(sys.executable).with_name('MTGA.exe')))
with tempfile.TemporaryDirectory(prefix='forge-engine-failure-') as temp:
    c=Coordinator.__new__(Coordinator);c.ipc=Path(temp);c.internet=False
    check('An unreported engine exit keeps the recovery instruction','Return Home' in c.engine_failure())
    atomic(c.ipc/'engine-error.json',dict(session=str(uuid.uuid4()),reason='Unmapped triggered target from Bojuka Bog',recoverable=False))
    check('A reported rules failure reaches the client with its actual source','Unmapped triggered target from Bojuka Bog' in c.engine_failure())
    (c.ipc/'engine-error.json').write_text('{unfinished')
    check('An incomplete failure receipt cannot break the coordinator','Return Home' in c.engine_failure())
    (c.ipc/'engine-error.json').write_text('[]')
    check('A non-object failure receipt cannot break the coordinator','Return Home' in c.engine_failure())
print(json.dumps(dict(checks=len(checks),passed=checks,scope='Authored protocol/deck fixtures, file/process ownership checks. No simulated result is counted as native gameplay.'),indent=2))
