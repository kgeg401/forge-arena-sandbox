using System;
using Newtonsoft.Json.Linq;
using ForgeArenaSandbox;

int tests=0;
void Check(bool success,string message)
{
    tests++;
    if(!success)throw new InvalidOperationException(message);
}
const string name="Hallowed Fountain";
const int group=69399;
JObject Entry(int life=40,int cost=2)=>new JObject{
    ["type"]="confirm",["context"]="life-payment",["lifeAmount"]=cost,
    ["landEntryPayment"]=true,["landName"]=name,["sourceGrpId"]=group,
    ["lifeBefore"]=life,["lifeAfter"]=life-cost,["landAlreadyTapped"]=false
};
ChoiceCaption? Show(JObject data,int life=40)=>ChoiceCaption.Describe(data,name,group,life);
var plain=Show(Entry());
Check(plain?.Accept=="Pay 2 Life" && plain.Decline=="Enter Tapped","response order");
Check(plain!.Question.Contains(name) && plain.Question.Contains("40 → 38"),"source and actual life delta");
Check(Show(Entry(1),1)==null,"can't afford");
Check(Show(Entry(2),2)!.Question.Contains("0 life"),"zero warning");
Check(Show(Entry(10,3),10)!.Accept=="Pay 3 Life","variable cost");
Check(Show(Entry(10,3),10)!.Question.Contains("10 → 7"),"variable cost preview");
foreach(string missing in new[]{"landName","lifeAfter","lifeBefore","landAlreadyTapped","sourceGrpId","lifeAmount","type","context"})
{
    var data=Entry();data.Remove(missing);
    Check(Show(data)==null,"missing "+missing);
}
foreach(var item in new (string field,JToken value)[]{("lifeAmount","2"),("lifeAmount",-1),("sourceGrpId",0),("sourceGrpId",123),("landName","Blood Crypt"),("lifeAfter",37),("lifeBefore",42),("landAlreadyTapped",0),("fetchLandPayment",true),("landManaPayment",true),("context","phyrexian-payment")})
{
    var data=Entry();data[item.field]=item.value;
    Check(Show(data)==null,"invalid "+item.field);
}
foreach(string flag in new[]{"landAlreadyTapped","landOtherTap","landOtherUntap"})
{
    var data=Entry();data[flag]=true;
    var result=Show(data);
    Check(result!=null && result.Accept=="Pay 2 Life" && result.Decline=="Don’t Pay" && result.Question.Contains(name),flag);
}
var fetch=Entry(40,1);
fetch.Remove("landEntryPayment");fetch.Remove("landAlreadyTapped");fetch["fetchLandPayment"]=true;
var costText=Show(fetch);
Check(costText?.Question.Contains("sacrifice")==true && costText.Accept=="Pay 1 Life" && costText.Decline=="Decline","fetch versus land");
fetch.Remove("fetchLandPayment");fetch["landManaPayment"]=true;
Check(Show(fetch)==null,"missing mana ability");
fetch["sourceAbilityId"]=1002;
fetch["manaOfferMask"]=2;
Check(Show(fetch)?.Question.Contains("blue mana")==true,"single literal");
fetch["manaOfferMask"]=31;
Check(!Show(fetch)!.Question.Contains("blue mana"),"no invented color for multi-output");
var generic=new JObject{["type"]="confirm",["context"]="life-payment",["lifeAmount"]=2,["prompt"]="Shock?"};
Check(Show(generic)?.Decline!="Enter Tapped","a name is not a replacement effect");
Check(Show(generic)!.Question.Contains("40 → 38"),"life delta");
var trigger=new JObject{["type"]="confirm",["context"]="optional-trigger",["triggerCostLife"]=1};
Check(Show(trigger)!.Accept=="Pay 1 Life","trigger life");
trigger.Remove("triggerCostLife");trigger["triggerCostMana"]=2;
Check(Show(trigger)!.Accept=="Pay 2" && Show(trigger)!.Question.Contains("2 mana"),"trigger mana");
trigger.Remove("triggerCostMana");
trigger["prompt"]="Use Hallowed Fountain: Draw a card. [Phase: Local Player]";
Check(Show(trigger)!.Question=="Hallowed Fountain — Draw a card.","omit diagnostics");
trigger["prompt"]="<color=red>unexpected markup";
Check(!Show(trigger)!.Question.Contains("<"),"markup");
trigger["prompt"]=new string('a',500);
Check(Show(trigger)!.Question.Length<90,"long rule");
Check(ChoiceCaption.Describe(trigger,null,0,20)==null,"no identity from hidden source");
Check(ChoiceCaption.Describe(Entry(),name,group,39)==null,"stale life");
Check(ChoiceCaption.Describe(Entry(),name,group+1,40)==null,"stale card group");
foreach(int mask in new[]{1,2,4,8,16,32})Check(ChoiceCaption.SingleManaColor(new JValue(mask))!=null,"mana "+mask);
foreach(int mask in new[]{0,-1,3,31,33,64})Check(ChoiceCaption.SingleManaColor(new JValue(mask))==null,"invalid mask "+mask);
Check(ChoiceCaption.NextMulliganSize(7,0,0,1)==7,"first free redraw");
Check(ChoiceCaption.NextMulliganSize(7,0,1,1)==6,"free redraw used");
Check(ChoiceCaption.NextMulliganSize(7,1,2,1)==5,"next paid redraw");
Check(ChoiceCaption.NextMulliganSize(7,0,0,0)==6,"duel first redraw");
Check(ChoiceCaption.NextMulliganSize(7,1,1,0)==5,"duel next redraw");
Check(ChoiceCaption.NextMulliganSize(7,6,6,0)==0,"last redraw");
Check(ChoiceCaption.NextMulliganSize(7,7,7,0)==0,"zero lower bound");
JObject Paid(int mask,int amount)=>new JObject{["tapLifeCost"]=amount,["printedManaMask"]=mask};
Check(ChoiceCaption.PaidTapHint(Paid(16,1))==("Green mana","Pay 1 life"),"green side of the picker");
Check(ChoiceCaption.PaidTapHint(Paid(31,1))==("Any color","Pay 1 life"),"any-color ability");
Check(ChoiceCaption.PaidTapHint(Paid(3,1))==null,"no inferred multi-color choice");
Check(ChoiceCaption.PaidTapHint(Paid(1,0))==null,"free action");
Check(ChoiceCaption.PaidTapHint(Paid(1,-1))==null,"invalid amount");
var mixed=Paid(4,1);mixed["manaOfferMask"]=32;
Check(ChoiceCaption.PaidTapHint(mixed)==null,"contradictory free and paid hints");
mixed.Remove("manaOfferMask");mixed["tapLifeCost"]="1";
Check(ChoiceCaption.PaidTapHint(mixed)==null,"untyped life amount");
mixed["tapLifeCost"]=1;mixed["printedManaMask"]="31";
Check(ChoiceCaption.PaidTapHint(mixed)==null,"untyped mana");
var symbols=new JObject{["type"]="confirm",["context"]="phyrexian-payment",["lifeAmount"]=2,["lifeBefore"]=20,["lifeAfter"]=16,
    ["manaAlternativeMask"]=4,["lifeReserved"]=2,["paymentSymbol"]=2,["paymentSymbolCount"]=3};
var preview=Show(symbols,20);
Check(preview!.Question.Contains("2 of 3") && preview.Question.Contains("20 → 16") && preview.Question.Contains("black mana") && preview.Decline=="Use Mana","pending symbols");
symbols["context"]="life-payment";
Check(Show(symbols,20)!.Question.Contains("20 → 16"),"alternative black payment");
symbols["lifeAfter"]=18;
Check(Show(symbols,20)==null,"unconfirmed life not ignored");
symbols["lifeReserved"]=0;
Check(Show(symbols,20)!.Question.Contains("20 → 18"),"using mana earlier");
symbols["lifeBefore"]=2;symbols["lifeAfter"]=0;
Check(Show(symbols,2)!.Question.Contains("0 life"),"last life substitution warning");
symbols["paymentSymbol"]=4;
Check(Show(symbols,2)==null,"invalid repeated symbol");
var taps=new JObject{["type"]="cards-effect",["context"]="tap-cost",["min"]=1,["max"]=1,["sourceLifeCost"]=1,["sourceManaMask"]=1,
    ["options"]=new JArray(new JObject{["entityKind"]="card",["identityVisible"]=true,["forgeId"]=67},new JObject{["entityKind"]="card",["identityVisible"]=true,["forgeId"]=68})};
Check(ChoiceCaption.TapSelection(taps)!.Question.Contains("white mana") && ChoiceCaption.TapSelection(taps)!.Question.Contains("1 life"),"identical land prompt");
taps["sourceManaMask"]=3;
Check(ChoiceCaption.TapSelection(taps)==null,"no prompt on ambiguous color");
taps["sourceManaMask"]=1;taps["options"]![0]!["identityVisible"]=false;
Check(ChoiceCaption.TapSelection(taps)==null,"no private card hint");
taps["options"]![0]!["identityVisible"]=true;taps["options"]![0]!["privateToSeat"]=2;
Check(ChoiceCaption.TapSelection(taps)==null,"another seat");
taps["max"]=2;
Check(ChoiceCaption.TapSelection(taps)==null,"no override of other tap costs");
JObject Refused()=>new JObject{["accepted"]=false,["unpaidX"]=3,["state"]=new JObject{
    ["decision"]=null,["canPass"]=true,["gameOver"]=false,["fidelityGap"]="",["prioritySeat"]=1}};
Check(ChoiceCaption.UnpaidX(Refused())==3,"return to manual priority after unaffordable X");
foreach(var n in new JToken[]{new JValue(0),new JValue(-1),new JValue("3"),new JValue(2147483648L),JValue.CreateNull()})
{
    var r=Refused();r["unpaidX"]=n;
    Check(ChoiceCaption.UnpaidX(r)==null,"invalid X diagnostic");
}
var ok=Refused();ok["accepted"]=true;
Check(ChoiceCaption.UnpaidX(ok)==null,"no X alert after a success");
foreach(var pair in new JObject{["decision"]=new JObject(),["fidelityGap"]="Missing action",["gameOver"]=true,["canPass"]=false,["prioritySeat"]=2})
{
    var r=Refused();r["state"]![pair.Key]=pair.Value;
    Check(ChoiceCaption.UnpaidX(r)==null,"unsafe priority boundary "+pair.Key);
}
Check(ChoiceCaption.PodOpening(4,1,"Local Player",7,0,0,1)==("You Go First","4-player Commander   ·   Free mulligan available"),"four-player opening");
Check(ChoiceCaption.PodOpening(10,2,"Bot 1",7,0,1,1)==("Bot 1 Goes First","10-player Commander   ·   Free mulligan used"),"ten-player second hand");
Check(ChoiceCaption.PodOpening(10,3,"<tag>Bot",7,1,2,1)==("Seat 3 Goes First","10-player Commander   ·   Keep this hand and return 1 card"),"invalid name");
Check(ChoiceCaption.PodOpening(4,3,"Bot 2",7,2,3,1)!.Value.Detail.EndsWith("2 cards"),"plural London return");
Check(ChoiceCaption.PodOpening(4,1,"Player",7,1,1,1)==null,"inconsistent hand");
Check(ChoiceCaption.PodOpening(2,1,"Player",7,0,0,0)==null,"unchanged duel");
Check(ChoiceCaption.PodOpening(4,5,"Bot",7,0,0,1)==null,"seat outside pod");
Console.WriteLine(tests+" caption checks passed.");
