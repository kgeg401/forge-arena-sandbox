using System;
using System.Text.RegularExpressions;
using System.Globalization;
using Newtonsoft.Json.Linq;

namespace ForgeArenaSandbox;

/// <summary>Text only. The rules owner offers the choice, and the native workflow owns both responses.</summary>
internal sealed class ChoiceCaption
{
    internal readonly string Question;
    internal readonly string? Accept, Decline;
    private ChoiceCaption(string question,string? accept=null,string? decline=null)
    {Question=question;Accept=accept;Decline=decline;}

    private static string Plain(string? text)
    {
        if(string.IsNullOrWhiteSpace(text) || text!.Length>1024 || text.IndexOfAny(new[]{'<','>','\u202e','\u202d'})>=0)return "";
        return Regex.Replace(text,@"\s+"," ").Trim();
    }

    private static string LifeTotal(int current,int cost)=>
        current==cost?"  Paying leaves you at 0 life.":"  ("+current+" → "+(current-cost)+")";

    // A failed payment returns the player to the same priority window. The
    // engine's typed receipt distinguishes it from an invalid state or crash.
    internal static int? UnpaidX(JObject response)
    {
        if(response["accepted"]?.Type!=JTokenType.Boolean || (bool)response["accepted"]! ||
           response["unpaidX"]?.Type!=JTokenType.Integer ||
           !int.TryParse(response["unpaidX"]!.ToString(),NumberStyles.None,CultureInfo.InvariantCulture,out int n) ||
           n<1 || response["state"] is not JObject state || (state["decision"]!=null && state["decision"]!.Type!=JTokenType.Null) ||
           state["gameOver"]?.Type!=JTokenType.Boolean || (bool)state["gameOver"]! ||
           state["canPass"]?.Type!=JTokenType.Boolean || !(bool)state["canPass"]! ||
           state["prioritySeat"]?.Type!=JTokenType.Integer || state["prioritySeat"]!.ToString()!="1" ||
           !string.IsNullOrEmpty((string?)state["fidelityGap"]))return null;
        return n;
    }

    // London mulligans show the full hand before bottoming. The question
    // asks for the size after one more redraw, not how many are on screen.
    internal static int NextMulliganSize(int offered,int toBottom,int taken,int free)
        => Math.Max(0,offered-toBottom-(taken<free?0:1));

    internal static (string Heading,string Detail)? PodOpening(int players,int starter,string? playerName,
        int offered,int toBottom,int taken,int free)
    {
        if(players is not (4 or 10) || starter<1 || starter>players || offered<1 || toBottom<0 ||
            toBottom>offered || taken<0 || free<0 || toBottom!=Math.Max(0,taken-free))return null;
        string name=Plain(playerName);
        string title=starter==1?"You Go First":name.Length>0 && name.Length<=22?name+" Goes First":"Seat "+starter+" Goes First";
        string status=taken<free?"Free mulligan available":
            toBottom==0 && free>0?"Free mulligan used":
            toBottom==0?"Keep your hand or redraw":"Keep this hand and return "+toBottom+(toBottom==1?" card":" cards");
        return (title,players+"-player Commander   ·   "+status);
    }

    internal static string? SingleManaColor(JToken? hint)
    {
        if(hint?.Type!=JTokenType.Integer || !int.TryParse(hint.ToString(),NumberStyles.None,CultureInfo.InvariantCulture,out int mask))return null;
        return mask switch{1=>"White",2=>"Blue",4=>"Black",8=>"Red",16=>"Green",32=>"Colorless",_=>null};
    }

    // A printed cost is display data. It never adds a selectable mana
    // option to the payment system or substitutes for the actual life choice.
    internal static (string Heading,string Cost)? PaidTapHint(JToken offer)
    {
        if(offer["manaOfferMask"]!=null || offer["tapLifeCost"]?.Type!=JTokenType.Integer ||
           !int.TryParse(offer["tapLifeCost"]!.ToString(),NumberStyles.None,CultureInfo.InvariantCulture,out int life) || life<=0)return null;
        var mask=offer["printedManaMask"];
        var color=SingleManaColor(mask);
        string? heading=color!=null ? color+" mana" : mask?.Type==JTokenType.Integer && mask.ToString()=="31" ? "Any color" : null;
        return heading==null ? null : (heading,"Pay "+life+" life");
    }

    internal static ChoiceCaption? TapSelection(JObject spec)
    {
        if((string?)spec["type"]!="cards-effect" || (string?)spec["context"]!="tap-cost" ||
           (int?)spec["min"]!=1 || (int?)spec["max"]!=1 || spec["options"] is not JArray options ||
           options.Count<2 || spec["sourceLifeCost"]?.Type!=JTokenType.Integer)return null;
        string? color=SingleManaColor(spec["sourceManaMask"])?.ToLowerInvariant();
        int life=(int)spec["sourceLifeCost"]!;
        if(color==null || life<0)return null;
        foreach(var o in options)
            if((string?)o["entityKind"]!="card" || (bool?)o["identityVisible"]!=true || o["forgeId"]?.Type!=JTokenType.Integer ||
               ((int?)o["privateToSeat"]??1)!=1)return null;
        string cost=life==0?"":"  You’ll be asked to pay "+life+" life.";
        return new ChoiceCaption("Choose a land to tap for "+color+" mana."+cost);
    }

    // Payment fields describe this one cost, never an inference from the land's name.
    internal static ChoiceCaption? Describe(JObject spec,string? visibleName,int visibleGroup,int currentLife)
    {
        string name=Plain(visibleName);
        if(name.Length>80 || (string?)spec["type"]!="confirm")return null;
        string? context=(string?)spec["context"];
        if(context=="life-payment" || context=="phyrexian-payment")
        {
            if(spec["lifeAmount"]?.Type!=JTokenType.Integer || (int)spec["lifeAmount"]!<=0)return null;
            int cost=(int)spec["lifeAmount"]!;
            string pay="Pay "+cost+" life";
            string yes="Pay "+cost+" Life";
            bool entry=spec["landEntryPayment"]?.Type==JTokenType.Boolean && (bool)spec["landEntryPayment"]!;
            bool fetch=spec["fetchLandPayment"]?.Type==JTokenType.Boolean && (bool)spec["fetchLandPayment"]!;
            bool mana=spec["landManaPayment"]?.Type==JTokenType.Boolean && (bool)spec["landManaPayment"]!;
            if(entry || fetch || mana)
            {
                if((entry?1:0)+(fetch?1:0)+(mana?1:0)!=1 || context!="life-payment" || name.Length==0 || visibleGroup<=0 ||
                   spec["sourceGrpId"]?.Type!=JTokenType.Integer || (int)spec["sourceGrpId"]! != visibleGroup ||
                   Plain((string?)spec["landName"])!=name || currentLife<cost ||
                   spec["lifeBefore"]?.Type!=JTokenType.Integer || (int)spec["lifeBefore"]! != currentLife ||
                   spec["lifeAfter"]?.Type!=JTokenType.Integer || (int)spec["lifeAfter"]! != currentLife-cost)return null;
                string life=LifeTotal(currentLife,cost);
                if(mana)
                {
                    if(spec["sourceAbilityId"]?.Type!=JTokenType.Integer || (int)spec["sourceAbilityId"]!<=0)return null;
                    string? color=SingleManaColor(spec["manaOfferMask"])?.ToLowerInvariant();
                    return new ChoiceCaption(pay+" to activate "+name+(color==null?"":" for "+color+" mana")+"?"+life,yes,"Decline");
                }
                if(fetch)return new ChoiceCaption(pay+" and sacrifice "+name+" to search your library?"+life,yes,"Decline");
                if(spec["landAlreadyTapped"]?.Type!=JTokenType.Boolean)return null;
                if(spec["landOtherUntap"]?.Type==JTokenType.Boolean && (bool)spec["landOtherUntap"]!)
                    return new ChoiceCaption("Another effect can untap "+name+". Pay "+cost+" life anyway?"+life,yes,"Don’t Pay");
                if((bool)spec["landAlreadyTapped"]!)
                    return new ChoiceCaption(name+" is already tapped. Paying "+cost+" life won’t untap it."+life,yes,"Don’t Pay");
                if(spec["landOtherTap"]?.Type==JTokenType.Boolean && (bool)spec["landOtherTap"]!)
                    return new ChoiceCaption("Another effect can still tap "+name+". Pay "+cost+" life anyway?"+life,yes,"Don’t Pay");
                return new ChoiceCaption(name+" enters tapped unless you pay "+cost+" life."+life,yes,"Enter Tapped");
            }
            if(spec["manaAlternativeMask"]!=null)
            {
                // The rules engine commits a run of life substitutions together.
                // Carry the prior choices into the preview of this symbol.
                string? color=SingleManaColor(spec["manaAlternativeMask"])?.ToLowerInvariant();
                if(cost!=2 || name.Length==0 || spec["lifeReserved"]?.Type!=JTokenType.Integer ||
                   spec["paymentSymbol"]?.Type!=JTokenType.Integer || spec["paymentSymbolCount"]?.Type!=JTokenType.Integer ||
                   spec["lifeBefore"]?.Type!=JTokenType.Integer || (int)spec["lifeBefore"]! != currentLife ||
                   spec["lifeAfter"]?.Type!=JTokenType.Integer)return null;
                int reserved=(int)spec["lifeReserved"]!,index=(int)spec["paymentSymbol"]!,total=(int)spec["paymentSymbolCount"]!;
                if(index<1 || index>total || reserved<0 || reserved%2!=0 || reserved/2>=index ||
                   (long)reserved+cost>currentLife || (int)spec["lifeAfter"]! != currentLife-reserved-cost)return null;
                string part=total>1?"   ·   "+index+" of "+total:"";
                string alternative=color==null?"mana":color+" mana";
                return new ChoiceCaption(name+part+"\n"+pay+" instead of "+alternative+"?"+LifeTotal(currentLife,reserved+cost),yes,"Use Mana");
            }
            if(context=="phyrexian-payment")
            {
                string question=Plain((string?)spec["prompt"]);
                if(question.Length>0 && question.Length<=125)return new ChoiceCaption(question,yes,"Pay Mana");
            }
            if(name.Length==0)return null;
            return new ChoiceCaption(pay+" for "+name+"?"+(cost<=currentLife?LifeTotal(currentLife,cost):""),yes,"Decline");
        }
        if(context=="discard-hand-payment")return new ChoiceCaption("Discard all the cards in your hand?","Discard Hand","Cancel");
        if(context=="retarget-copy")return new ChoiceCaption("Choose new targets for the copy?","Change Targets","Keep Targets");
        if(context=="optional-trigger" && name.Length>0)
        {
            int life=spec["triggerCostLife"]?.Type==JTokenType.Integer?(int)spec["triggerCostLife"]!:0;
            int mana=spec["triggerCostMana"]?.Type==JTokenType.Integer?(int)spec["triggerCostMana"]!:0;
            if(life>0 && mana==0 && life<=currentLife)
                return new ChoiceCaption("Pay "+life+" life to use "+name+"’s ability?"+LifeTotal(currentLife,life),"Pay "+life+" Life","Decline");
            if(mana>0 && life==0)
                return new ChoiceCaption("Pay "+mana+" mana to use "+name+"’s ability?","Pay "+mana,"Decline");
            string effect=Plain((string?)spec["prompt"]);
            int info=effect.IndexOf(" [",StringComparison.Ordinal);
            if(info>=0)effect=effect.Substring(0,info);
            string lead="Use "+name+": ";
            if(effect.StartsWith(lead,StringComparison.Ordinal))effect=effect.Substring(lead.Length);
            if(effect.StartsWith(name+" (",StringComparison.Ordinal))
                effect=Regex.Replace(effect.Substring(name.Length),@"^ \(\d+\):\s*","");
            if(effect.Length==0 || effect.Length+name.Length>125 || effect.Contains("Ability$") || effect.Contains(" | "))
                return new ChoiceCaption("Use the triggered ability of "+name+"?","Use Ability","Decline");
            return new ChoiceCaption(name+" — "+effect,"Use Ability","Decline");
        }
        if(context=="effect-confirmation" || context=="unless-payment" || context=="optional-card-cost" ||
           context=="replacement-choice" || context=="exile-payment" || context=="optional-trigger")
        {
            string question=Plain((string?)spec["prompt"]);
            if(question.Length>3 && question.Length<=150 && question!="Choose" && !question.Contains(" | ") && !question.Contains("Ability$"))
                return new ChoiceCaption(question);
            if(name.Length!=0)return new ChoiceCaption("Use the ability of "+name+"?");
        }
        return null;
    }
}
