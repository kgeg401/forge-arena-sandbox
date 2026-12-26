using System;
using System.Runtime.CompilerServices;
using System.Collections.Generic;
using HarmonyLib;
using WorkflowVisuals;
using Wotc.Mtga.DuelScene;
using Wotc.Mtga.DuelScene.Interactions;
using Wotc.Mtga.DuelScene.Interactions.OptionalAction;
using Wotc.Mtga.Loc;
using Wotc.Mtgo.Gre.External.Messaging;

namespace ForgeArenaSandbox;

/// <summary>Use the existing prompt strip and styled buttons, with their own callbacks and input bindings.</summary>
internal static class NativeChoiceCaptions
{
    internal static Func<GREToClientMessage,ChoiceCaption?>? Current;
    internal static Func<GREToClientMessage,(string Heading,string Detail)?>? PodOpening;
    // The stock opening browser talks about just one opponent. Keep its
    // buttons, London count and card picker, but identify the whole pod.
    [HarmonyPostfix,HarmonyPatch(typeof(Wotc.Mtga.DuelScene.Interactions.Mulligan.MulliganWorkflow),"OnBrowserOpened")]
    private static void Opening(WorkflowBase __instance)
    {
        var request=__instance.BaseRequest?.OriginalMessage;
        if(request==null || PodOpening?.Invoke(request) is not { } text)return;
        var browser=AccessTools.PropertyGetter(__instance.GetType(),"_mulliganBrowser")?.Invoke(__instance,null);
        if(browser is not Wotc.Mtga.DuelScene.Browsers.MulliganBrowser opening)return;
        opening.HeaderText=text.Heading;
        opening.SubheaderText=text.Detail;
    }
    internal static Func<int,int,int,(string Heading,string Cost)?>? PaidTap;
    private static readonly ConditionalWeakTable<Prompt,ChoiceCaption> Captions=new();

    private static ChoiceCaption? For(WorkflowBase workflow)
    {
        var request=workflow?.BaseRequest?.OriginalMessage;
        if(request==null)return null;
        if(workflow?.GetType()==typeof(OptionalActionMessageWorkflow) && request.OptionalActionMessage!=null ||
           request.SelectNReq?.Prompt?.PromptId==14426)return Current?.Invoke(request);
        return null;
    }

    // The battlefield treats group members as interchangeable, routing a click
    // on the back land to the front one. Spread just the offered mana sources
    // while this payment owns the input. Keep normal grouping everywhere else.
    [HarmonyPostfix,HarmonyPatch(typeof(Wotc.Mtga.DuelScene.Interactions.SelectN.SelectionWorkflow),"CanStack")]
    private static void SeparatePaymentLands(WorkflowBase __instance,GreClient.CardData.ICardDataAdapter __0,
        GreClient.CardData.ICardDataAdapter __1,ref bool __result)
    {
        if(!__result || __0==null || __1==null || __0.InstanceId==__1.InstanceId)return;
        var request=__instance.BaseRequest?.OriginalMessage;
        if(request?.SelectNReq?.Prompt?.PromptId!=14426)return;
        var ids=request.SelectNReq.Ids;
        if(ids.Contains(__0.InstanceId) && ids.Contains(__1.InstanceId) && Current?.Invoke(request)!=null)
            __result=false;
    }

    // The built-in ability browser already positions a heading for each choice.
    // Attribute the label to its actual action, independent of the card order.
    [HarmonyPostfix,HarmonyPatch(typeof(ModalBrowserProvider_ClientSide),nameof(ModalBrowserProvider_ClientSide.GetCardHeaderData))]
    private static void ManaHint(DuelScene_CDC __0, ModalBrowserProvider_ClientSide.ModalBrowserData ____browserData,
                                 ref BrowserCardHeader.BrowserCardHeaderData? __result)
    {
        if(!string.IsNullOrEmpty(__result?.HeaderText) || !string.IsNullOrEmpty(__result?.SubheaderText) ||
           __0==null || ____browserData?.GreActionByCardView==null ||
           !____browserData.GreActionByCardView.TryGetValue(__0,out var action) ||
           action.ActionType!=ActionType.ActivateMana)return;
        if(action.ManaSelections.Count==0)
        {
            var paid=PaidTap?.Invoke((int)action.InstanceId,(int)action.GrpId,(int)action.AbilityGrpId);
            if(paid.HasValue)__result=new BrowserCardHeader.BrowserCardHeaderData(paid.Value.Heading,paid.Value.Cost);
            return;
        }
        if(action.ManaSelections.Count!=1)return;
        var selection=action.ManaSelections[0];
        if(selection.InstanceId!=action.InstanceId || selection.AbilityGrpId!=action.AbilityGrpId || selection.Options.Count!=1)return;
        var mana=selection.Options[0].Mana;
        if(mana.Count!=1 || mana[0].Count!=1)return;
        string color=mana[0].Color.ToString();
        if(color is "White" or "Blue" or "Black" or "Red" or "Green" or "Colorless")
            __result=new BrowserCardHeader.BrowserCardHeaderData(color+" mana","");
    }

    [HarmonyPrefix,HarmonyPatch(typeof(WorkflowBase),"OnUpdatePrompt")]
    private static void Present(WorkflowBase __instance,WorkflowPrompt __0)
    {
        var text=For(__instance);
        if(text==null || __0==null)return;
        // The workflow may reuse its container. Give this display its own prompt
        // identity without changing either the request or the rules response.
        var display=__0.GrePrompt?.Clone() ?? new Prompt();
        Captions.Add(display,text);
        __0.GrePrompt=display;
    }

    [HarmonyPrefix,HarmonyPatch(typeof(PromptTextProvider),nameof(PromptTextProvider.GetPromptText),new[]{typeof(Prompt)})]
    private static bool Text(Prompt __0,ref string __result)
    {
        if(__0==null || !Captions.TryGetValue(__0,out var text))return true;
        __result=text.Question;
        return false;
    }

    [HarmonyPrefix,HarmonyPatch(typeof(WorkflowBase),"OnUpdateButtons")]
    private static void Label(WorkflowBase __instance)
    {
        var text=For(__instance);
        if(text?.Accept==null || text.Decline==null)return;
        var buttons=__instance.Buttons?.WorkflowButtons;
        // Only this exact two-response workflow has the fixed AllowYes, CancelNo order.
        if(buttons==null || buttons.Count!=2 || buttons[1].Tag!=ButtonTag.Secondary)return;
        buttons[0].ButtonText=LocalLabel.Text(text.Accept);
        buttons[1].ButtonText=LocalLabel.Text(text.Decline);
    }
}

internal sealed class LocalLabel : IClientLocProvider
{
    private readonly string _label;
    private LocalLabel(string label){_label=label;}
    internal static MTGALocalizedString Text(string value)=>new MTGALocalizedString(new LocalLabel(value)){Key=value};
    public string GetLocalizedText(string key,params (string,string)[] args)=>_label;
    public string GetLocalizedTextForLanguage(string key,string language,params (string,string)[] args)=>_label;
    public bool TryGetLocalizedTextForLanguage(string key,string language,(string,string)[] args,out string value){value=_label;return key==_label;}
    public bool DoesContainTranslation(string key)=>key==_label;
    public bool IsDisposed()=>false;
    public IEnumerable<string> GetKeys()=>new[]{_label};
    public void OpenConnection(){}
    public void CloseConnection(){}
}
