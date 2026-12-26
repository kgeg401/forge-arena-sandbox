using System;
using System.IO;
using System.Linq;
using System.Collections.Generic;
using System.Collections;
using HarmonyLib;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using UnityEngine;
using UnityEngine.Events;
using UnityEngine.UI;
using TMPro;
using Wotc.Mtga.Loc;
using MTGA.Loc;
using AssetLookupTree.Payloads.Prefab;
using Core.Code.AssetLookupTree.AssetLookup;
using Wizards.Mtga;
using Wizards.Mtga.Assets;

namespace ForgeArenaSandbox;

// Original owned screen prefabs; this adapter supplies only offline navigation/data.
internal sealed class NativeClientShell
{
    private static NativeClientShell? _active;
    private readonly string _root;
    private readonly PAPA _papa;
    private readonly Action<string> _log;
    private bool _constructing;
    private HomePageContentController? _home;
    private NavBarController? _nav;
    private NativeDeckScreen? _decks;
    private NativePlayMenu? _play;
    private NativePackChamber? _packs;
    private NativeClientDialogs? _dialogs;
    private NativeDisplayProfile? _display;
    private NativeProfileMenu? _profiles;
    private readonly MonoBehaviour _runner;
    private readonly Action _startMatch;
    private readonly Func<IEnumerator> _endMatch;
    private readonly Action _spectatePod;
    private readonly Func<JObject?> _matchNotice;
    private readonly Func<(bool eligible,string? pendingLand)> _suspension;
    private bool _suspended;
    private readonly List<(TMP_Text text,string original,Localize[] localization)> _resumeLabels=new();
    private bool _awaitingSuspend;
    private string? _resumeAttempt;
    private (string session,string message,bool recoverable)? _pendingBridgeFailure;
    private string? _pendingFailureReport;
    private string? _manualReport;
    private float _manualReportDeadline;
    private SharedJsonFile? _manualReportStatus;
    private readonly HashSet<string> _reportedBridgeFailures=new HashSet<string>();
    private string _session="";
    private string? _matchRequest;
    private bool _matchActive;
    private bool _returning;
    private bool _awaitingReturn;
    private float _returnDeadline;
    private bool _cancelRequested;
    private string? _reportedServiceError;
    private int? _waitingForEngine;
    private string? _rulesSession;
    private bool _reportedPodElimination;
    private (string session,uint state)? _reportedX;
    private readonly HashSet<string> _reportedUnavailableActions=new HashSet<string>();
    private DateTime _queuedAt;
    private Guid? _queuedDeckId;
    private bool _warmingPacks;
    private float _packsDeadline;
    private GameObject? _loading;
    private CustomButton? _cancel;
    private CustomButton? _copyInvitation;
    private bool _internetQueue;
    private int _networkMenuStep;
    private string? _networkInvitation;
    private Action? _deferredMenuAction;
    private TMP_Text? _progress;
    private string _queueMessage="";
    private string _screen="starting";
    private string? _error;
    public NativeMenuSurface Surface {get;private set;}=null!;
    public void ShowPodDetails(string message){
        if(!_matchActive || _returning || _dialogs?.IsOpen!=false)return;
        var sections=message.Split(new[]{"\n\n"},StringSplitOptions.RemoveEmptyEntries);
        var pages=sections.Length>1?sections.Skip(1).Select(s=>sections[0]+"\n\n"+s).ToArray():new[]{message};
        _dialogs.ShowPages("Commander damage",pages);
    }
    public NativeClientShell(string root,PAPA papa,Action<string> log,MonoBehaviour runner,Action startMatch,Func<IEnumerator> endMatch,Action spectatePod,Func<JObject?> matchNotice,Func<(bool eligible,string? pendingLand)> suspension){_root=root;_papa=papa;_log=log;_runner=runner;_startMatch=startMatch;_endMatch=endMatch;_spectatePod=spectatePod;_matchNotice=matchNotice;_suspension=suspension;}
    public void ReportBridgeFailure(string? session,string message,bool recoverable=false)
    {
        session??=_rulesSession; // Constructor failures precede bridge assignment.
        if(session==null || session!=_rulesSession || _matchRequest==null || _returning || string.IsNullOrWhiteSpace(message))return;
        if(!_reportedBridgeFailures.Contains(session+"\n"+message))_pendingBridgeFailure=(session!,message,recoverable);
    }
    private void PollBridgeFailure()
    {
        if(_pendingBridgeFailure==null || _dialogs==null || _dialogs.IsOpen)return;
        var failure=_pendingBridgeFailure.Value;_pendingBridgeFailure=null;
        if(failure.session!=_rulesSession || _matchRequest==null || _returning)return;
        _reportedBridgeFailures.Add(failure.session+"\n"+failure.message);
        if(failure.recoverable)_dialogs.Show("Action not completed",failure.message+"\n\nYour match is still open. You can try another action.","Continue");
        else
        {
            _pendingFailureReport=JsonConvert.SerializeObject(new{schema=1,session=_session,requestId=_matchRequest,code="NATIVE_DISPLAY_FAILED"});
            _dialogs.Show("Local match display stopped",failure.message+"\n\nYour decks and collection are preserved.","Return Home",()=>
            {
                if(!_matchActive){CancelQueue();return;}
                var suspension=_suspension();
                RequestReturn(suspension.eligible,pendingLand:suspension.pendingLand);
            });
        }
    }
    private static bool Owned(Component obj)=>_active!=null && (_active._constructing || (_active.Surface!=null && obj.transform.IsChildOf(_active.Surface.Root)));
    private static bool SkipOnline(Component __instance)=>!Owned(__instance);
    private static void Clear(UnityEventBase value){for(int i=0;i<value.GetPersistentEventCount();i++)value.SetPersistentListenerState(i,UnityEventCallState.Off);value.RemoveAllListeners();}
    private void Bind(CustomButton button,Action action){Clear(button.OnClick);button.Interactable=true;button.OnClick.AddListener(()=>Act(action));}
    private void Act(Action action){_error=null;try{action();}catch(Exception ex){_error=ex.ToString();_log(_error);_dialogs?.Show("Sandbox could not complete that action",ex.Message);}WriteStatus();}
    private void DeferMenu(Action action){if(_deferredMenuAction==null)_deferredMenuAction=action;}
    public void Open()
    {
        if(_home!=null){Home();return;}
        _active=this;
        var harmony=new Harmony("local.forge-arena.client-shell");
        harmony.Patch(AccessTools.Method(typeof(MatchSceneManager),"ExitMatchScene"),prefix:new HarmonyMethod(typeof(NativeClientShell),nameof(ExitLocalMatch)));
        harmony.Patch(AccessTools.Method(typeof(SettingsMenu),"Open"),postfix:new HarmonyMethod(typeof(NativeClientShell),nameof(LocalSettingsHelp)));
        var sessionPath=Path.Combine(_root,"client-session.json");
        if(File.Exists(sessionPath))
        {
            var session=JObject.Parse(File.ReadAllText(sessionPath));_session=(string)session["session"]!;
            if(!NativeClientWindow.SetTitle((string?)session["displayVersion"]??""))_log("The sandbox window title could not be applied.");
        }
        foreach(var spec in new[]{(typeof(NavBarController),new[]{"Awake","Start","OnEnable","OnDestroy"}),(typeof(HomePageContentController),new[]{"OnDestroy"}),(typeof(HomeCarouselController),new[]{"Awake","OnDestroy"})})
            foreach(string method in spec.Item2){var original=AccessTools.Method(spec.Item1,method);if(original!=null)harmony.Patch(original,prefix:new HarmonyMethod(typeof(NativeClientShell),nameof(SkipOnline)));}
        Surface=new NativeMenuSurface(_papa);
        _display=new NativeDisplayProfile(_root);
        _dialogs=new NativeClientDialogs(_papa);
        _constructing=true;
        try
        {
            _home=AssetLoader.Instantiate<HomePageContentController>(_papa.AssetLookupSystem.GetPrefabPath<HomePrefab,HomePageContentController>(),Surface.Root);
            Stretch(_home.transform);_home.enabled=false;
            foreach(var field in new[]{"_billboardController","CarouselController"})
            {var value=AccessTools.Field(typeof(HomePageContentController),field)?.GetValue(_home) as Behaviour;if(value!=null)value.enabled=false;}
            _home.transform.Find("SafeZone/Banners")?.gameObject.SetActive(false);
            _home.MainButton.UpdateState(PlayBladeState.Ready);
            var main=_home.MainButton.GetComponent<CustomButton>();
            if(main!=null)Bind(main,Play);
            else {var button=_home.MainButton.GetComponent<Button>();Clear(button.onClick);button.onClick.AddListener(()=>Act(Play));}
            _nav=AssetLoader.Instantiate<NavBarController>(_papa.AssetLookupSystem.GetPrefabPath<NavBarPrefab,NavBarController>(),Surface.Root);
            _nav.enabled=false;
            foreach(var button in new[]{_nav.ProfileButton,_nav.StoreButton,_nav.MasteryButton,_nav.AchievementsButton,_nav.LearnButton,_nav.MailboxButton,_nav.VaultButton})if(button!=null)button.gameObject.SetActive(false);
            _nav.CurrenciesContainer.SetActive(false);
            _nav.DeckViewToggle.gameObject.SetActive(false);
            foreach(string field in new[]{"_wildcardButton","_navBarTokenView","_vaultContainer","_mailboxContainer","_learnContainer"})
            {
                var value=AccessTools.Field(typeof(NavBarController),field)?.GetValue(_nav);
                if(value is GameObject obj)obj.SetActive(false);else if(value is Component component && component.gameObject!=_nav.gameObject)component.gameObject.SetActive(false);
            }
            foreach(var field in typeof(NavBarController).GetFields())
                if(field.FieldType==typeof(GameObject) && (field.Name.EndsWith("Overlay") || field.Name.EndsWith("Lock") || field.Name.EndsWith("Indicator")))
                    (field.GetValue(_nav) as GameObject)?.SetActive(false);
            Bind(_nav.HomeButton,Home);Bind(_nav.DecksButton,Decks);Bind(_nav.PacksButton,Packs);
            _nav.ProfileButton.gameObject.SetActive(true);Bind(_nav.ProfileButton,Profiles);
            _nav.OptionsButton.gameObject.SetActive(true);Bind(_nav.OptionsButton,()=>_runner.StartCoroutine(OpenSettings()));
            Home();
            _log("Original Home and navigation prefabs opened with offline routes.");
        }
        finally{_constructing=false;WriteStatus();}
    }
    private static void Stretch(Transform value){if(value is RectTransform rect){rect.anchorMin=Vector2.zero;rect.anchorMax=Vector2.one;rect.offsetMin=Vector2.zero;rect.offsetMax=Vector2.zero;}}
    private void RequireMenu(){if(_matchActive || _matchRequest!=null || _returning || _awaitingReturn)throw new InvalidOperationException("Finish or cancel the current match before changing screens.");if(_warmingPacks)throw new InvalidOperationException("The original Packs screen is still loading.");}
    public void FlushProfile(){_decks?.FlushProfile();_display?.Flush();}
    public void Home(){if(!_suspended){if(_matchRequest!=null && !_matchActive && !_returning && !_awaitingReturn){CancelQueue();return;}RequireMenu();}_packs?.Hide();_play?.Hide();_decks?.Hide();_home!.gameObject.SetActive(true);_screen="home";Select(_nav?.HomeButton);WriteStatus();}
    private void Decks(){RequireMenu();_packs?.Hide();_play?.Hide();_home!.gameObject.SetActive(false);if(_decks==null)_decks=new NativeDeckScreen(_root,_papa,_log,Surface,_dialogs);_decks.Open();_screen="decks";Select(_nav!.DecksButton);}
    private void Packs(){RequireMenu();_play?.Hide();_decks?.Hide();if(_packs==null)_packs=new NativePackChamber(_root,_papa,_log,Surface);_packs.Open();_home!.gameObject.SetActive(false);_screen="packs";Select(_nav!.PacksButton);if(!_packs.Ready){_warmingPacks=true;_packsDeadline=Time.realtimeSinceStartup+60;_screen="loading-packs";Surface.Camera.enabled=false;_nav!.gameObject.SetActive(false);_dialogs!.ShowLoading("Preparing packs…");}}
    private void Play()
    {
        if(_suspended)
        {
            _resumeAttempt=Send("resume-live",new JObject{["matchRequestId"]=_matchRequest});
            SetSuspended(false);_cancelRequested=false;_reportedBridgeFailures.Clear();_queuedAt=DateTime.UtcNow;
            ShowQueue("Reopening your match…");_screen="queue";return;
        }
        RequireMenu();_packs?.Hide();if(_decks==null){_decks=new NativeDeckScreen(_root,_papa,_log,Surface,_dialogs);_decks.Open();}_decks.Hide();_home!.gameObject.SetActive(true);if(_play==null)_play=new NativePlayMenu(_root,_papa,Surface,_decks,_runner,(q,id)=>Act(()=>Join(q,id)),id=>Act(()=>{_play?.Hide();Decks();_decks.EditDeck(id);}));_play.Open();_screen="play";
    }
    private void SetSuspended(bool value)
    {
        _suspended=value;
        if(value)
        {
            foreach(var text in _home!.MainButton.GetComponentsInChildren<TMP_Text>(true))
            {
                if(string.IsNullOrWhiteSpace(text.text))continue;
                var localization=text.GetComponents<Localize>().Where(item=>item.enabled).ToArray();
                foreach(var item in localization)item.enabled=false;
                _resumeLabels.Add((text,text.text,localization));
                text.text="Resume Match";
            }
        }
        else
        {
            foreach(var (text,original,localization) in _resumeLabels)
            {
                text.text=original;
                foreach(var item in localization)item.enabled=true;
            }
            _resumeLabels.Clear();
        }
    }
    private void Profiles()
    {
        RequireMenu();_packs?.Hide();_play?.Hide();
        if(_decks==null){_decks=new NativeDeckScreen(_root,_papa,_log,Surface,_dialogs);_decks.Open();}_decks.Hide();
        _profiles=_profiles??new NativeProfileMenu(_root,_papa,_dialogs!,_decks.NameInputTemplate,DeferMenu,Home);
        _home!.gameObject.SetActive(true);_screen="profiles";Select(_nav?.ProfileButton);_profiles.Open();
    }
    private string Send(string action,JObject? extra=null)
    {
        var value=extra??new JObject();value["schema"]=1;value["session"]=_session;value["id"]=Guid.NewGuid().ToString();value["action"]=action;
        string target=Path.Combine(_root,"client-service.request.json");
        if(File.Exists(target))throw new InvalidOperationException("A local client request is still being processed.");
        File.WriteAllText(target+".pending",value.ToString(Formatting.Indented));File.Move(target+".pending",target);
        return (string)value["id"]!;
    }
    private void Join(string queue,Guid id)
    {
        if(_matchActive || _matchRequest!=null)return; // Ignore a repeated native Play click.
        if(!Guid.TryParse(_session,out _))throw new InvalidOperationException("Start this client with the dedicated launcher before starting a bot match.");
        var deck=_decks!.DeckById(id);var gaps=_decks.Library.MatchGaps(deck,queue);if(gaps.Length>0)throw new InvalidDataException(string.Join("\n",gaps));
        string target=Path.Combine(_root,"client-service-status.json");
        var service=JObject.Parse(File.ReadAllText(target));if((string?)service["session"]!=_session || !new[]{"idle","cancelled","error"}.Contains((string?)service["phase"]) || !DateTimeOffset.TryParse((string?)service["utc"],out var heartbeat) || DateTimeOffset.UtcNow-heartbeat>TimeSpan.FromSeconds(15))throw new InvalidOperationException("The local match service is not ready. Close and reopen the client.");
        _matchRequest=Guid.NewGuid().ToString();
        _queuedDeckId=id;
        _internetQueue=queue=="SandboxCommanderInternet";_networkMenuStep=0;_networkInvitation=null;
        _cancelRequested=false;_reportedServiceError=null;_waitingForEngine=null;_rulesSession=null;_reportedPodElimination=false;_reportedUnavailableActions.Clear();_queuedAt=DateTime.UtcNow;
        var request=new JObject{["schema"]=1,["session"]=_session,["id"]=_matchRequest,["action"]="start",["queue"]=queue,["deckId"]=id.ToString()};
        string path=Path.Combine(_root,"client-service.request.json");if(File.Exists(path)){_matchRequest=null;throw new InvalidOperationException("A local match request is still pending.");}
        File.WriteAllText(path+".pending",request.ToString());File.Move(path+".pending",path);
        _play?.Hide();ShowQueue(queue=="SandboxCommanderInternet"?"Opening your private Commander room…":"Starting the local Forge bot…");_screen="queue";_log("Queued "+queue+" with saved deck "+id);
    }
    private void ShowQueue(string message)
    {
        if(_loading==null)
        {
            _loading=AssetLoader.Instantiate(_papa.AssetLookupSystem.GetPrefabPath<LoadingPanelPrefab,GameObject>(),Surface.Root);Stretch(_loading.transform);
            _progress=_loading.GetComponentsInChildren<TMP_Text>(true).FirstOrDefault();
            if(_progress==null)throw new NotSupportedException("Installed native loading panel has no text control.");
            foreach(var loc in _progress.GetComponents<Localize>())loc.enabled=false;
            _cancel=UnityEngine.Object.Instantiate(_home!.MainButton.GetComponent<CustomButton>(),_loading.transform);_cancel.name="Cancel local matchmaking";
            Bind(_cancel,CancelQueue);_cancel.SetText("Cancel");
            var rect=(RectTransform)_cancel.transform;rect.anchorMin=rect.anchorMax=new Vector2(.5f,.25f);rect.pivot=new Vector2(.5f,.5f);rect.anchoredPosition=Vector2.zero;rect.sizeDelta=new Vector2(300,75);rect.localScale=Vector3.one;
        }
        _queueMessage=message;_loading.SetActive(true);_cancel!.gameObject.SetActive(true);_progress!.gameObject.SetActive(true);_progress.text=message;
        _home!.MainButton.gameObject.SetActive(false);
        _nav!.gameObject.SetActive(false);
    }
    private void HideQueue(){_copyInvitation?.gameObject.SetActive(false);_loading?.SetActive(false);_cancel?.gameObject.SetActive(false);_nav!.gameObject.SetActive(true);_home!.MainButton.gameObject.SetActive(true);}
    private void SubmitNetworkChoice(bool host)
    {
        if(_matchRequest==null || !_internetQueue || _cancelRequested)return;
        var choice=new JObject{["mode"]=host?"host":"join"};
        if(!host)
        {
            string invitation=GUIUtility.systemCopyBuffer.Trim();
            if(invitation.Length==0 || invitation.Length>2048 || !Uri.TryCreate(invitation,UriKind.Absolute,out var uri) || uri.Scheme!="https" || uri.Fragment.Length<2)
            {_networkMenuStep=0;throw new InvalidOperationException("Copy the complete private invitation, including the part after #, then choose Join copied invite.");}
            choice["invitation"]=invitation;
        }
        string path=Path.Combine(_root,"forge-ipc","network-choice.json");
        if(File.Exists(path))throw new InvalidOperationException("A private room choice is already pending.");
        File.WriteAllText(path+".pending",choice.ToString(Formatting.None));File.Move(path+".pending",path);
    }
    private bool PollNetworkLobby()
    {
        string path=Path.Combine(_root,"forge-ipc","network-status.json");if(!File.Exists(path))return false;
        JObject status;using(var stream=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.ReadWrite|FileShare.Delete))using(var reader=new StreamReader(stream))status=JObject.Parse(reader.ReadToEnd());
        if((string?)status["clientSession"]!=_session || (string?)status["requestId"]!=_matchRequest)return false;
        if((string?)status["message"] is string message && _progress!=null)_progress.text=_queueMessage=message;
        if((string?)status["lobbyPhase"]=="choose" && _networkMenuStep==0 && !_dialogs!.IsOpen)
        {
            _networkMenuStep=1;
            _dialogs.Choose("Private Commander","Host a room, or copy your friend's complete invitation and join it. Two players, 40 life, your own saved decks.",new (string,Action)[]{
                ("Host room",()=>DeferMenu(()=>SubmitNetworkChoice(true))),
                ("Join copied invite",()=>DeferMenu(()=>SubmitNetworkChoice(false))),
                ("Cancel",()=>DeferMenu(CancelQueue))});
        }
        if((string?)status["invitation"] is string invitation && invitation.Length>0)
        {
            _networkInvitation=invitation;
            if(_copyInvitation==null)
            {
                _copyInvitation=UnityEngine.Object.Instantiate(_cancel!,_loading!.transform);_copyInvitation.name="Copy private invitation";
                Bind(_copyInvitation,()=>{if(_networkInvitation!=null)GUIUtility.systemCopyBuffer=_networkInvitation;});_copyInvitation.SetText("Copy invitation");
                ((RectTransform)_copyInvitation.transform).anchorMin=((RectTransform)_copyInvitation.transform).anchorMax=new Vector2(.5f,.4f);
            }
            _copyInvitation.gameObject.SetActive(true);
        }
        return true;
    }
    private void CancelQueue(){if(_matchRequest==null || _cancelRequested)return;Send("cancel",new JObject{["matchRequestId"]=_matchRequest});_cancelRequested=true;_queueMessage="Cancelling the local match…";if(_progress!=null)_progress.text=_queueMessage;}
    private static bool ExitLocalMatch(MatchSceneManager __instance){if(_active==null || !_active._matchActive)return true;_active.RequestReturn();return false;}
    public void RequestReturn()=>RequestReturn(false);
    private void RequestReturn(bool suspend,string? retryAttempt=null,string? pendingLand=null){if(!_matchActive || _returning)return;_returning=true;_screen="returning-home";_runner.StartCoroutine(ReturnHome(suspend,retryAttempt,pendingLand));}
    private IEnumerator ReturnHome(bool suspend,string? retryAttempt,string? pendingLand)
    {
        yield return _endMatch();
        _matchActive=false;_returning=false;_awaitingReturn=true;_returnDeadline=Time.realtimeSinceStartup+25;Surface.SetVisible(true);_nav!.gameObject.SetActive(true);
        _awaitingSuspend=suspend;
        var request=new JObject{["matchRequestId"]=_matchRequest};
        if(retryAttempt!=null)request["resumeAttempt"]=retryAttempt;
        if(pendingLand!=null)request["pendingLand"]=pendingLand;
        Send(retryAttempt!=null?"retry-live":suspend?"suspend-live":"match-ended",request);
        _screen="queue";ShowQueue("Returning Home…");
    }
    private void PollService()
    {
        if(_matchRequest==null || _returning)return;
        string path=Path.Combine(_root,"client-service-status.json");if(!File.Exists(path))return;
        JObject service;using(var stream=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.ReadWrite|FileShare.Delete))using(var reader=new StreamReader(stream))service=JObject.Parse(reader.ReadToEnd());
        if((string?)service["session"]!=_session)return;
        if(!DateTimeOffset.TryParse((string?)service["utc"],out var heartbeat) || DateTimeOffset.UtcNow-heartbeat>TimeSpan.FromSeconds(15))
        {
            // A paused coordinator can miss heartbeats while the same game is
            // healthy. Never close another dialog, submit a move or replay one.
            if(_matchActive && !_awaitingReturn && (string?)service["phase"]=="playing" &&
               (string?)service["requestId"]==_matchRequest && _rulesSession!=null &&
               (string?)service["engineSession"]==_rulesSession && (int?)service["enginePid"] is int engine && engine>0 &&
               (_waitingForEngine==null || _waitingForEngine==engine))
            {
                if(_dialogs?.IsOpen==false){_waitingForEngine=engine;_dialogs.ShowServiceDelay();}
                return;
            }
            if(_reportedServiceError!="heartbeat")
            {
                _reportedServiceError="heartbeat";_error="The local match service stopped responding. Close and reopen the client.";
                _dialogs!.Show("Local match service unavailable",_error,"Close client",()=>Application.Quit());
            }
            return;
        }
        if((string?)service["requestId"]!=_matchRequest)return;
        string? phase=(string?)service["phase"];
        if(_waitingForEngine.HasValue)
        {
            if(phase=="playing" && (_rulesSession==null || (string?)service["engineSession"]!=_rulesSession ||
               (int?)service["enginePid"]!=_waitingForEngine))return;
            if(phase!="playing" && phase!="error" && !_awaitingReturn)return;
            _dialogs?.DismissServiceDelay();
            _waitingForEngine=null;
        }
        if(_awaitingReturn)
        {
            if(_awaitingSuspend && phase=="suspended")
            {
                _awaitingReturn=false;_awaitingSuspend=false;_error=null;HideQueue();SetSuspended(true);Home();
                if(_resumeAttempt!=null)
                {
                    _resumeAttempt=null;
                    _dialogs!.Confirm("Board could not reopen",(string?)service["message"]??"You can try Resume Match again.","End Match",()=>DeferMenu(CancelQueue));
                }
                return;
            }
            // A failed engine may still report its old error in the frame that
            // Return Home sends match-ended. Wait for that operation's outcome.
            if(phase=="idle" || _awaitingSuspend && phase=="error")
            {
                _awaitingReturn=false;_awaitingSuspend=false;_error=null;_matchRequest=null;HideQueue();Home();
                if(phase=="error")_dialogs!.Show("Match could not be suspended",(string?)service["message"]??"The rules engine exited.");
            }
            else if(Time.realtimeSinceStartup>_returnDeadline && _reportedServiceError!="return-timeout")
            {
                _reportedServiceError="return-timeout";
                _dialogs!.Show("Local match did not close","The local match service did not finish closing. Reopen the client to recover; your saved decks and collection are preserved.","Close client",()=>Application.Quit());
            }
            return;
        }
        if(_suspended && phase=="suspended")return;
        if(_suspended)SetSuspended(false);
        if(_resumeAttempt!=null && phase=="suspended" && (string?)service["resumeAttempt"]==_resumeAttempt && !_cancelRequested)
        {
            _resumeAttempt=null;HideQueue();SetSuspended(true);Home();
            _dialogs!.Confirm("Match could not resume",(string?)service["message"]??"Forge is still running.","End Match",()=>DeferMenu(CancelQueue));
            return;
        }
        if(_matchActive)
        {
            if(phase=="error" && _reportedServiceError!=(string?)service["message"])
            {
                _error=_reportedServiceError=(string?)service["message"]??"The local rules engine stopped.";
                _dialogs!.Show("Local match stopped",_error,"Return Home",RequestReturn);
            }
            else if(phase=="playing")PollUnavailableActions();
            return;
        }
        if(phase=="ready" && !_cancelRequested)
        {
            bool reopening=service["liveResumeSha256"]!=null;
            if(reopening && (_resumeAttempt==null || _resumeAttempt!=(string?)service["resumeAttempt"]))return;
            try
            {
                var engine=JObject.Parse(File.ReadAllText(Path.Combine(_root,"forge-ipc","state.json")));
                if((string?)engine["session"]!=(string?)service["engineSession"])throw new InvalidDataException("The local match session changed before the board opened.");
                if(reopening && !RecoveryStartGuard.Allows(_root,Path.Combine(_root,"forge-ipc"),(string)engine["session"]!,engine))
                    throw new InvalidDataException("The suspended match position could not be verified before reopening the board.");
                _rulesSession=(string?)engine["session"];
                HideQueue();Surface.SetVisible(false);_matchActive=true;_screen="match";
                _startMatch();
                if((bool?)service["recovered"]==true || reopening){_pendingBridgeFailure=null;_dialogs?.DismissMatchFailure();}
                Send("match-started",new JObject{["matchRequestId"]=_matchRequest});
                _resumeAttempt=null;
            }
            catch(Exception error) when(reopening)
            {
                _log(error.ToString());_matchActive=true;RequestReturn(true,_resumeAttempt);return;
            }
            catch{_matchActive=false;Surface.SetVisible(true);throw;}
            if(_queuedDeckId is Guid played){try{_decks!.RecordPlayed(played);}catch(Exception error){_log("Could not record last-played time; match continues: "+error.Message);}_queuedDeckId=null;}
        }
        else if(new[]{"idle","cancelled","error"}.Contains(phase))
        {
            _resumeAttempt=null;_error=phase=="error"?(string?)service["message"]:null;_matchRequest=null;HideQueue();Home();
            if(_error!=null)_dialogs!.Show("Match could not start",_error);
        }
        else if(_internetQueue && !_cancelRequested && PollNetworkLobby()){}
        else if(_progress!=null)_progress.text=_queueMessage=(string?)service["message"]??"Starting local match…";
    }
    private void Select(CustomButton? selected){if(_nav==null)return;foreach(var b in new[]{_nav.HomeButton,_nav.DecksButton,_nav.PacksButton,_nav.ProfileButton})b.GetComponent<Animator>()?.SetBool("Selected",b==selected);_nav.transform.SetAsLastSibling();}
    private IEnumerator OpenSettings()
    {
        var task=Pantry.Get<SettingsMenuHost>().Open();while(!task.IsCompleted)yield return null;
        if(task.IsFaulted)Act(()=>throw task.Exception!.GetBaseException());
    }
    private static void LocalSettingsHelp(SettingsMenu __instance)
    {
        if(_active==null)return;
        foreach(var button in __instance.GetComponentsInChildren<CustomButton>(true).Where(b=>b.name=="Button_Concede"))
        {
            bool eliminated=_active._matchActive && _active._reportedPodElimination;
            foreach(var text in button.GetComponentsInChildren<TMP_Text>(true)){foreach(var loc in text.GetComponents<Localize>())loc.enabled=false;text.text=eliminated?"Return Home":"Concede";}
            if(eliminated)button.gameObject.SetActive(true);
            _active.Bind(button,eliminated?(Action)(()=>{__instance.OnCloseClicked();_active.RequestReturn();}):__instance.ConcedeButton_OnClick);
        }
        foreach(var button in __instance.GetComponentsInChildren<CustomButton>(true).Where(b=>b.name=="Link_ReportABug" || b.name=="Link_LocalClientHelp"))
        {
            button.name="Link_ReportABug";
            foreach(var text in button.GetComponentsInChildren<TMP_Text>(true)){foreach(var loc in text.GetComponents<Localize>())loc.enabled=false;text.text="Report a bug";}
            _active.Bind(button,()=>{__instance.OnCloseClicked();_active.DeferMenu(_active.ReportBug);});
        }
    }
    private void ReportBug()
    {
        if(_manualReport!=null){_dialogs!.Show("Preparing report","Your session report is already being prepared. Your match stays open.");return;}
        _dialogs!.Confirm("Report a bug","Save a short technical session log and open a GitHub draft. Add details and screenshots, attach the log, then submit. Private cards, decks, invitations and sign-in data are excluded. Your match stays open.","Create report",()=>DeferMenu(BeginReport));
    }
    private void BeginReport()
    {
        string id=Guid.NewGuid().ToString(),path=Path.Combine(_root,"manual-report.request.json");
        if(File.Exists(path))throw new InvalidOperationException("A report request is already being processed.");
        File.WriteAllText(path+".pending",JsonConvert.SerializeObject(new{schema=1,session=_session,id}));File.Move(path+".pending",path);
        _manualReport=id;_manualReportDeadline=Time.realtimeSinceStartup+30;
        _manualReportStatus=new SharedJsonFile(Path.Combine(_root,"manual-report-status.json"));
    }
    private void PollManualReport()
    {
        if(_manualReport==null || _dialogs==null || _dialogs.IsOpen)return;
        JObject? status=null;
        try{status=_manualReportStatus?.Read();}catch(Exception error) when(error is IOException || error is UnauthorizedAccessException || error is JsonException){}
        if((string?)status?["session"]==_session && (string?)status?["id"]==_manualReport)
        {
            string result=(string?)status?["status"]??"";
            if(result=="ready"){
                bool opened=(bool?)status?["browserOpened"]==true,folder=(bool?)status?["folderOpened"]==true;
                string saved=Path.Combine(_root,"bug-reports",_manualReport);
                _manualReport=null;
                _dialogs.Show("Bug report ready",(opened?"The GitHub draft is open. ":"The browser could not open. ")+(folder?"The report folder is open. ":"")+"Add details and screenshots, then drag session-report.txt into the draft and submit. Nothing has been posted yet.\n\nSaved report: "+saved);return;
            }
            if(result=="failed" || result=="busy"){
                _manualReport=null;_dialogs.Show("Report not ready",result=="busy"?"Please wait a few seconds before creating another report.":"The report could not be saved. Your match is still open. Try again from Settings.");return;
            }
        }
        if(Time.realtimeSinceStartup>_manualReportDeadline){_manualReport=null;_dialogs.Show("Report not confirmed","The report service did not confirm in time. Your match is still open. Check the bug-reports folder before trying again.");}
    }
    public void Poll()
    {
        PollManualReport();
        if(_pendingFailureReport!=null)
        {
            try{if(StatusJsonFile.TryWrite(Path.Combine(_root,"client-failure.json"),_pendingFailureReport))_pendingFailureReport=null;}
            catch(Exception error) when(error is IOException || error is UnauthorizedAccessException || error is System.ComponentModel.Win32Exception){_pendingFailureReport=null;_log("The local failure report could not be queued.");}
        }
        // The original dialog invokes its callback before hiding itself.
        if(_deferredMenuAction!=null && _dialogs?.IsOpen==false){var action=_deferredMenuAction;_deferredMenuAction=null;Act(action);}
        _display?.Poll();
        _decks?.Poll();
        _packs?.Poll();
        if(_screen=="play" && _play!=null && !_play.IsOpen){_screen="home";Select(_nav?.HomeButton);}
        if(_warmingPacks && _packs!.Ready){_warmingPacks=false;Surface.Camera.enabled=true;_nav!.gameObject.SetActive(true);_dialogs!.HideLoading();_screen="packs";Select(_nav.PacksButton);}
        if(_warmingPacks && Time.realtimeSinceStartup>_packsDeadline)
        {
            _warmingPacks=false;Surface.Camera.enabled=true;_nav!.gameObject.SetActive(true);_dialogs!.HideLoading();
            _packs?.Hide();_screen="home";_home!.gameObject.SetActive(true);Select(_nav.HomeButton);
            _dialogs.Show("Packs did not finish loading","The installed Packs screen could not become ready. Your local collection was preserved. Return Home and try again.");
        }
        PollService();
        PollBridgeFailure();
        var request=Path.Combine(_root,"client-ui.request.json");
        if(File.Exists(request))
        {
            var value=JObject.Parse(File.ReadAllText(request));File.Delete(request);
            bool accepted=false;
            Act(()=>
            {
                if(value["expectedScreen"]!=null && (string?)value["expectedScreen"]!=_screen)throw new InvalidOperationException("The native screen changed; inspect again.");
                switch((string?)value["op"])
                {
                    case "home":Home();break;case "decks":Decks();break;case "play":Play();break;case "packs":Packs();break;case "profiles":Profiles();break;case "inspect":Dump();break;
                    case "settings":_runner.StartCoroutine(OpenSettings());break;
                    case "settings-report":
                        var settings=UnityEngine.Object.FindFirstObjectByType<SettingsMenu>()??throw new InvalidOperationException("The original Settings menu is not open.");
                        settings.GetComponentsInChildren<CustomButton>(false).Single(b=>b.name=="Link_ReportABug" && b.Interactable).OnClick.Invoke();break;
                    case "dialog-button":_dialogs!.Click((string)value["label"]!);break;
                    case "profile-name":_dialogs!.SetInput((string)value["text"]!);break;
                    case "resume-match":
                        RequireMenu();
                        var recovery=JObject.Parse(File.ReadAllText(Path.Combine(_root,"client-service-status.json")));
                        if(_matchRequest!=null || (string?)recovery["session"]!=_session || (string?)recovery["phase"]!="ready" || (bool?)recovery["recovered"]!=true || !Guid.TryParse((string?)recovery["requestId"],out _))throw new InvalidOperationException("No verified recovered match is ready.");
                        _matchRequest=(string)recovery["requestId"]!;_cancelRequested=false;_reportedServiceError=null;_reportedPodElimination=false;_reportedUnavailableActions.Clear();_queuedAt=DateTime.UtcNow;
                        ShowQueue("Restoring your game…");_screen="queue";break;
                    case "select-deck":_play!.SelectDeck(Guid.Parse((string)value["id"]!));break;
                    case "return-home":RequestReturn();break;
                    case "click":
                        var button=Surface.Root.GetComponentsInChildren<CustomButton>(false).Single(b=>PathOf(b.transform)==(string?)value["path"]);
                        if(!button.Interactable)throw new InvalidOperationException("The original native button is disabled.");button.OnClick.Invoke();break;
                    case "tab":
                        var tab=Surface.Root.GetComponentsInChildren<CustomTab>(false).Single(t=>t.name==(string?)value["name"]);
                        if(tab.Locked)throw new InvalidOperationException("The original native tab is locked.");tab.OnClicked();break;
                    default:throw new InvalidDataException("Unknown local client action.");
                }
                accepted=true;
            });
            File.WriteAllText(Path.Combine(_root,"client-ui-result.json"),JsonConvert.SerializeObject(new{requestId=(string?)value["requestId"],utc=DateTime.UtcNow,accepted,error=accepted?null:_error,screen=_screen}));
        }
        WriteStatus();
    }
    private void Dump()=>File.WriteAllText(Path.Combine(_root,"client-ui-tree.json"),JsonConvert.SerializeObject(Surface.Root.GetComponentsInChildren<Transform>(true).Select(t=>new{path=PathOf(t),active=t.gameObject.activeSelf,components=t.GetComponents<Component>().Select(c=>c?.GetType().FullName),rect=t is RectTransform r?new{anchors=r.anchorMin.ToString()+" "+r.anchorMax.ToString(),pivot=r.pivot.ToString(),position=r.anchoredPosition.ToString(),size=r.sizeDelta.ToString(),scale=r.localScale.ToString()}:null,group=t.GetComponent<CanvasGroup>()?.alpha,image=t.GetComponent<Image>()?.color.ToString()}),Formatting.Indented));
    private void PollUnavailableActions()
    {
        if(_dialogs==null || _dialogs.IsOpen || _rulesSession==null)return;
        var state=_matchNotice();
        if(state==null || (string?)state["session"]!=_rulesSession)return;
        if((string?)state["bridgeFailure"] is string failure && !string.IsNullOrEmpty(failure)){
            ReportBridgeFailure(_rulesSession,failure,(bool?)state["recoverableFailure"]==true);return;
        }
        if((int?)state["unpaidX"] is int unpaid && unpaid>0 && (uint?)state["paymentState"] is uint paymentState &&
           (bool?)state["requestPending"]!=true && (bool?)state["decisionPending"]!=true && _reportedX!=(_rulesSession,paymentState))
        {
            _reportedX=(_rulesSession,paymentState);
            _dialogs.Show("Couldn’t pay for X = "+unpaid,
                "Choose a smaller value for X or tap your mana sources first.","Continue");
            return;
        }
        if((bool?)state["pod"]==true && (bool?)state["localLost"]==true && (bool?)state["gameOver"]!=true)
        {
            if(!_reportedPodElimination && (bool?)state["requestPending"]!=true){
                _reportedPodElimination=true;
                if((string?)state["stage"]=="Play")_dialogs.Choose("Eliminated from the pod","Your seat has been eliminated. Watch the remaining players finish, or return Home to start another match.","Return Home",RequestReturn,"Watch match",()=>Act(_spectatePod));
                else _dialogs.Show("Eliminated from the pod","Your seat was eliminated before play began. Return Home to start another match.","Return Home",RequestReturn);
            }
            return;
        }
        if((bool?)state["decisionPending"]==true)return;
        var messages=new List<string>();
        foreach(var item in (JArray?)state["unavailableActions"]??new JArray())
        {
            string name=(string?)item["name"]??"Card",key=name+":"+(string?)item["action"];
            if(!_reportedUnavailableActions.Add(key))continue;
            string? reason=(string?)item["reason"];
            string detail=reason?.StartsWith("Convoke, improvise or waterbend",StringComparison.Ordinal)==true?"Its convoke, improvise or waterbend payment choice is not connected yet.":reason?.StartsWith("Choosing X",StringComparison.Ordinal)==true?"Choosing X for this spell is not connected yet.":"This action needs a choice that is not connected yet.";
            messages.Add(name+": "+detail);
        }
        if(messages.Count>0)_dialogs.Show("Card action unavailable",string.Join("\n\n",messages)+"\n\nThe rest of the match can continue.","Continue");
    }
    private void WriteStatus()=>StatusJsonFile.TryWrite(Path.Combine(_root,"client-ui-status.json"),JsonConvert.SerializeObject(new{utc=DateTime.UtcNow,screen=_screen,error=_error,nativeHome=_home!=null,nativeNavigation=_nav!=null,persistent=true,matchRequest=_matchRequest,matchActive=_matchActive,cancelRequested=_cancelRequested,queueMessage=_queueMessage,dialogOpen=_dialogs?.IsOpen,profileInputFocused=_dialogs?.NameInputFocused,dialogButtons=_dialogs?.Buttons(),unavailableActionsReported=_reportedUnavailableActions.ToArray(),selection=_play?.Snapshot(),buttons=Surface==null?null:Surface.Root.GetComponentsInChildren<CustomButton>(false).Select(b=>new{name=b.name,enabled=b.Interactable,path=PathOf(b.transform)}).ToArray()},Formatting.Indented));
    private static string PathOf(Transform node){var names=new List<string>();for(;node!=null;node=node.parent)names.Add(node.name);names.Reverse();return string.Join("/",names);}
}
