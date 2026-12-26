using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using Newtonsoft.Json.Linq;
using Wotc.Mtgo.Gre.External.Messaging;

namespace ForgeArenaSandbox;

/// <summary>
/// Research-only translation of explicit Forge choices to shipped GRE controls.
/// Parser/response parity is tested headlessly; rendered acceptance is separate.
/// Does not assign modal ability IDs or localized prompts by guessing.
/// </summary>
internal static class SharedChoiceProtocol
{
    internal static CardColor ColorType(string name)=>name.ToLowerInvariant() switch
    {
        "white"=>CardColor.White,"blue"=>CardColor.Blue,"black"=>CardColor.Black,"red"=>CardColor.Red,"green"=>CardColor.Green,"colorless"=>CardColor.Colorless,
        _=>throw new NotSupportedException("Unmapped offered color "+name)
    };
    private static int Integer(JToken? value)
    {
        if(value?.Type!=JTokenType.Integer || (long)value<int.MinValue || (long)value>int.MaxValue)
            throw new InvalidDataException("Shared choice requires an exact bounded integer");
        return (int)value;
    }
    private static JObject Spec(JObject decision)
    {
        if((string?)decision["kind"]!="choice" || decision["choice"] is not JObject spec || Integer(spec["schema"])!=1)
            throw new InvalidDataException("Unknown shared choice contract");
        if(spec["options"] is not JArray || spec["type"]?.Type!=JTokenType.String)
            throw new InvalidDataException("Incomplete shared choice contract");
        return spec;
    }
    private static Dictionary<int,JToken> Options(JObject spec)
    {
        var offered=new Dictionary<int,JToken>();
        foreach(var option in (JArray)spec["options"]!)
            if(!offered.TryAdd(Integer(option["choiceId"]),option))throw new InvalidDataException("Duplicate shared option identity");
        return offered;
    }
    private static int NativeId(JToken option,Func<int,int> cardId,int playerCount)
    {
        if((string?)option["entityKind"]=="player")
        {
            int seat=Integer(option["targetSeat"]);if(seat<1 || seat>playerCount)throw new InvalidDataException("Unmapped player seat");return seat;
        }
        int id=cardId(Integer(option["forgeId"]));if(id<=playerCount)throw new InvalidDataException("Card identity overlaps player seats");return id;
    }
    private static (string Zone,string Sub) Group(string name)=>name switch
    {
        "top"=>("ZoneType_Library","SubZoneType_Top"),
        "bottom"=>("ZoneType_Library","SubZoneType_Bottom"),
        "graveyard"=>("ZoneType_Graveyard","SubZoneType_None"),
        _=>throw new NotSupportedException("Unmapped shared partition group "+name)
    };
    // Native localization IDs from Arena 15161. Match the offered object,
    // operation and bounds, never a card's name or Forge's English question.
    private static JObject Prompt(int id)=>new JObject{["promptId"]=id};
    private static JObject SelectionPrompt(string kind,JObject spec,Dictionary<int,JToken> options)
    {
        int min=Integer(spec["min"]),max=Integer(spec["max"]);
        string? context=(string?)spec["context"];
        if(kind=="look" && min==0 && max==0)return Prompt(104); // Acknowledge, no selectable card.
        if(kind=="card-name")return Prompt(5209);
        if(kind=="colors" && max==1)
        {
            if(context=="mana-color")return Prompt(80);
            if(options.Values.All(o=>ColorType((string)o["color"]!)!=CardColor.Colorless))return Prompt(118);
        }
        if(kind is not ("entities" or "cards-effect" or "cards-zone" or "sacrifice" or "discard-effect"))return Prompt(23);
        int players=options.Values.Count(o=>(string?)o["entityKind"]=="player");
        if(players>0)return Prompt(players==options.Count && max==1?1437:97);
        if(kind=="discard-effect" || kind=="cards-effect" && context=="discard-cost")
        {
            if(min==max && min>0)
            {
                // Same pluralization slot as the native cleanup discard.
                var p=Prompt(14);
                p["parameters"]=new JArray(new JObject{["parameterName"]="NumberOfCards",["type"]="ParameterType_Number",["numberValue"]=min});
                return p;
            }
            if(min==0 && max>0 && max==options.Count)return Prompt(1480);
            if(min==0 && max is 2 or 3)return Prompt(max==2?4064:1293);
        }
        if(min==max && min>0)
        {
            if(kind=="sacrifice" || kind=="cards-effect" && context=="sacrifice-cost")
                return Prompt(min switch{1=>1781,2=>2930,_=>97});
            if(kind=="cards-effect")
            {
                if(context=="tap-cost" && min==1)return Prompt(14426);
                if(context=="return-cost" && min==1)return Prompt(1499);
                if(context=="exile-cost")return Prompt(min switch{1=>1117,2=>1045,3=>3700,_=>12352});
            }
            if(min==2)return Prompt(193);
        }
        return Prompt(max==1?2428:97);
    }

    // Leave source order and ordinal labels intact. For two different effects
    // from the same source, distinguish them with the supplied visible rule.
    // Never add an extra prompt parameter: its position is the response ID.
    private static string[] EffectLabels(JToken[] options,string[] labels)
    {
        var result=(string[])labels.Clone();
        for(int i=0;i<options.Length;i++)
        {
            var option=options[i];var label=labels[i];int mark=label.LastIndexOf(" (#",StringComparison.Ordinal);
            if(mark<1 || !label.EndsWith(")",StringComparison.Ordinal) ||
               !int.TryParse(label.Substring(mark+3,label.Length-mark-4),out int ordinal) || ordinal!=i+1 ||
               option["effectSourceForgeId"]?.Type!=JTokenType.Integer || option["description"]?.Type!=JTokenType.String ||
               (bool?)option["identityVisible"]==false || (int?)option["privateToSeat"] is int seat && seat!=1)continue;
            string text=(string)option["description"]!;
            // Source IDs and trigger diagnostics such as [Phase: …] aren't UI.
            int bracket=text.IndexOf('[');if(bracket>=0)text=text.Substring(0,bracket);
            string name=label.Substring(0,mark);
            text=System.Text.RegularExpressions.Regex.Replace(text,@"\s*\([0-9]+\)(?=:|$)","").Trim();
            if(text.StartsWith(name+":",StringComparison.Ordinal))text=text.Substring(name.Length+1).TrimStart();
            if(text.Length==0 || text.Any(char.IsControl) || text.Contains('<') || text.Contains('>'))continue;
            text=text.Replace("CARDNAME",name).Replace("NICKNAME",name);
            if(text.Length>84){int cut=text.LastIndexOf(' ',80);if(cut<20)continue;text=text.Substring(0,cut)+"…";}
            result[i]=label+" — "+text;
        }
        return result.Distinct(StringComparer.Ordinal).Count()==labels.Length?result:labels;
    }
    internal static bool CanCancelX(JObject spec)=>(string?)spec["type"]=="number" &&
        (string?)spec["context"]=="announce-x" && spec["cancelX"]?.Type==JTokenType.Boolean && (bool)spec["cancelX"]!;

    public static JObject Request(JObject decision,Func<int,int> cardId,uint stateId,uint messageId,int playerCount=4)
    {
        var spec=Spec(decision);var options=Options(spec);string kind=(string)spec["type"]!;
        JObject payload;string type,key;
        if(kind=="partition")
        {
            var groups=((JArray)spec["groups"]!).Select(v=>(string)v!).ToArray();
            if(groups.Length!=2 || groups[0]!="top" || (groups[1]!="bottom" && groups[1]!="graveyard"))throw new NotSupportedException("Unmapped partition shape");
            int count=Integer(spec["count"]);if(count!=options.Count)throw new InvalidDataException("Partition cardinality differs");
            payload=new JObject{["instanceIds"]=new JArray(options.Values.Select(o=>NativeId(o,cardId,playerCount))),["groupType"]="GroupType_Ordered",["context"]=groups[1]=="bottom"?"GroupingContext_Scry":"GroupingContext_Surveil",
                ["groupSpecs"]=new JArray(groups.Select(g=>{var zone=Group(g);return new JObject{["lowerBound"]=0,["upperBound"]=count,["zoneType"]=zone.Zone,["subZoneType"]=zone.Sub};}))};
            type="GREMessageType_GroupReq";key="groupReq";
        }
        else if(kind=="number")
        {
            int min=Integer(spec["min"]),max=Integer(spec["max"]);if(min<0 || max<min)throw new NotSupportedException("Arena numeric control cannot represent these bounds");
            // X is a value, not the total cost (e.g. {X}{X}). Keep ordinary
            // amount, die, and counter choices on the generic control.
            bool chooseX=(string?)spec["context"]=="announce-x" && spec["sourceForgeId"]!=null;
            payload=new JObject{["minValue"]=min,["maxValue"]=max,["stepSize"]=1,["numericInputType"]=chooseX?"NumericInputType_ChooseX":"NumericInputType_ChooseAnyAmount"};
            type="GREMessageType_NumericInputReq";key="numericInputReq";
        }
        else if(kind=="confirm")
        {
            payload=new JObject{["recipientIds"]=new JArray(1)};type="GREMessageType_OptionalActionMessage";key="optionalActionMessage";
            if(spec["lifeAmount"]!=null)
            {
                int amount=Integer(spec["lifeAmount"]);string? context=(string?)spec["context"];
                if(amount<0 || context is not ("life-payment" or "phyrexian-payment"))throw new InvalidDataException("Invalid life-payment presentation context");
                // Owned pinned Prompts 8167 / LocId 530697: Pay {2, Number} life?
                // The amount is supplied by Forge's actual cost, never parsed
                // from a card name or a translated free-text question.
                // Localization arguments are positional: {2, Number} reads
                // slot two even though the first source slot is not printed.
                payload["prompt"]=new JObject{["promptId"]=8167,["parameters"]=new JArray(
                    new JObject{["parameterName"]="CardId",["type"]="ParameterType_Number",["numberValue"]=cardId(Integer(spec["sourceForgeId"]))},
                    new JObject{["parameterName"]="Number",["type"]="ParameterType_Number",["numberValue"]=amount})};
            }
            else if(spec["energyAmount"]!=null)
            {
                int amount=Integer(spec["energyAmount"]);
                if(amount<=0 || (string?)spec["context"]!="energy-payment")throw new InvalidDataException("Invalid energy-payment presentation context");
                // Exact original fixed-cost energy questions in the pinned
                // Prompts table, including their original energy symbols.
                int energyPrompt=amount switch {1=>1151,2=>1150,3=>12672,4=>13635,_=>0};
                if(energyPrompt!=0)payload["prompt"]=new JObject{["promptId"]=energyPrompt};
            }
            else if((string?)spec["context"]=="discard-hand-payment")
                payload["prompt"]=new JObject{["promptId"]=1079};
            else if((string?)spec["context"]=="return-payment")
            {
                // Original Prompts 3641 / LocId 103017 names the actual card
                // returned as a cost, not the target of the resolving effect.
                payload["prompt"]=new JObject{["promptId"]=3641,["parameters"]=new JArray(
                    new JObject{["parameterName"]="CardId",["type"]="ParameterType_Number",["numberValue"]=cardId(Integer(spec["sourceForgeId"]))})};
            }
        }
        else if(kind=="modes")
        {
            int source=cardId(Integer(spec["sourceForgeId"])),parent=Integer(spec["nativeParentAbilityId"]);
            int min=Integer(spec["min"]),max=Integer(spec["max"]);bool repeats=(bool)spec["repeats"]!;
            var modes=options.Values.Select(o=>Integer(o["nativeAbilityId"])).ToArray();
            if(parent<=0 || modes.Any(id=>id<=0) || modes.Distinct().Count()!=modes.Length || min<0 || max<min || !repeats && max>modes.Length)throw new InvalidDataException("Modal choice lacks unambiguous source-bound native identities");
            var modal=new JObject{["abilityGrpId"]=parent,["minSel"]=min,["maxSel"]=max,["repeatedSelectAllowed"]=repeats,["modalOptions"]=new JArray(modes.Select(id=>new JObject{["grpId"]=id}))};
            payload=new JObject{["castingTimeOptionReq"]=new JArray(new JObject{["ctoId"]=1,["castingTimeOptionType"]="CastingTimeOptionType_Modal",["isRequired"]=true,["affectorId"]=source,["modalReq"]=modal})};
            type="GREMessageType_CastingTimeOptionsReq";key="castingTimeOptionsReq";
        }
        else if(kind=="piles")
        {
            if(Integer(spec["min"])!=1 || Integer(spec["max"])!=1 || options.Count!=2)throw new InvalidDataException("Choose one of exactly two offered piles");
            var seen=new HashSet<int>();var groups=new JArray();
            foreach(var entry in options)
            {
                var option=entry.Value;if(option["forgeIds"] is not JArray ids || option["faceDown"]?.Type!=JTokenType.Boolean)throw new InvalidDataException("Pile lacks members or explicit visibility");
                var native=new JArray();foreach(var id in ids){int forge=Integer(id);if(!seen.Add(forge))throw new InvalidDataException("Pile members overlap");native.Add(cardId(forge));}
                groups.Add(new JObject{["groupId"]=entry.Key,["ids"]=native,["isFacedown"]=(bool)option["faceDown"]!,["zoneType"]="ZoneType_Revealed"});
            }
            payload=new JObject{["minSel"]=1,["maxSel"]=1,["sourceId"]=cardId(Integer(spec["sourceForgeId"])),["groups"]=groups};type="GREMessageType_SelectNGroupReq";key="selectNGroupReq";
        }
        else if(kind is "abilities" or "options")
        {
            var values=options.Values.ToArray();int min=Integer(spec["min"]),max=Integer(spec["max"]);var labels=values.Select(o=>(string)o["label"]!).ToArray();
            if(min<0 || max<min || max>values.Length || labels.Any(string.IsNullOrWhiteSpace) || labels.Distinct(StringComparer.Ordinal).Count()!=labels.Length || (bool?)spec["repeats"]!=false)throw new InvalidDataException("Invalid explicit native ability choice");
            int promptId=Integer(spec["nativePromptId"]);
            if(kind=="options" && promptId==23)
            {
                if((string?)spec["context"]=="replacement-order" && min==1 && max==1)promptId=74;
                if((string?)spec["context"]=="optional-costs" && max==1)promptId=1103;
                labels=EffectLabels(values,labels);
            }
            payload=new JObject{["minSel"]=min,["maxSel"]=max,["context"]="SelectionContext_Resolution",["optionContext"]="OptionContext_Resolution",["listType"]="SelectionListType_Dynamic",["idType"]="IdType_PromptParameterIndex",["ids"]=new JArray(Enumerable.Range(0,values.Length)),["validationType"]="SelectionValidationType_NonRepeatable",["prompt"]=new JObject{["promptId"]=promptId,["parameters"]=new JArray(labels.Select((label,index)=>new JObject{["parameterName"]="option"+index,["type"]="ParameterType_NonLocalizedString",["stringValue"]=label}))}};
            type="GREMessageType_SelectNReq";key="selectNReq";
        }
        else if(kind=="type")
        {
            string list=(string?)spec["typeKind"] switch{"SubType"=>"SubTypes","CardType"=>"CardTypes","SuperType"=>"SuperTypes",_=>throw new NotSupportedException("Unmapped source type-selection family")};
            var ids=options.Values.Select(o=>Integer(o["nativeTypeId"])).ToArray();
            if(ids.Distinct().Count()!=ids.Length || Integer(spec["max"])!=1)throw new InvalidDataException("Invalid source-bound type selection");
            payload=new JObject{["minSel"]=Integer(spec["min"]),["maxSel"]=1,["context"]="SelectionContext_Resolution",["optionContext"]="OptionContext_Resolution",["listType"]="SelectionListType_StaticSubset",["staticList"]="StaticList_"+list,["idType"]="IdType_None",["ids"]=new JArray(ids),["validationType"]="SelectionValidationType_NonRepeatable"};
            type="GREMessageType_SelectNReq";key="selectNReq";
        }
        else if(kind=="card-name")
        {
            var titles=options.Values.Select(o=>Integer(o["nativeTitleId"])).ToArray();
            if(Integer(spec["min"])!=1 || Integer(spec["max"])!=1 || titles.Any(id=>id<=0) || titles.Distinct().Count()!=titles.Length)throw new InvalidDataException("Card-name selection lacks unique source-bound title IDs");
            payload=new JObject{["minSel"]=1,["maxSel"]=1,["context"]="SelectionContext_Resolution",["optionContext"]="OptionContext_Resolution",["listType"]="SelectionListType_StaticSubset",["staticList"]="StaticList_CardNames",["idType"]="IdType_None",["ids"]=new JArray(titles),["validationType"]="SelectionValidationType_NonRepeatable"};
            type="GREMessageType_SelectNReq";key="selectNReq";
        }
        else if(kind=="colors")
        {
            var colors=options.Values.Select(o=>(int)ColorType((string)o["color"]!)).ToArray();int min=Integer(spec["min"]),max=Integer(spec["max"]);
            if(min<0 || max<min || max>colors.Length || colors.Distinct().Count()!=colors.Length || (bool?)spec["repeats"]!=false)throw new InvalidDataException("Invalid color selection");
            payload=new JObject{["minSel"]=min,["maxSel"]=max,["context"]="SelectionContext_Resolution",["optionContext"]="OptionContext_Resolution",["listType"]="SelectionListType_StaticSubset",["staticList"]="StaticList_CardColors",["ids"]=new JArray(colors),["validationType"]="SelectionValidationType_NonRepeatable"};
            type="GREMessageType_SelectNReq";key="selectNReq";
        }
        else if(kind=="counter-type")
        {
            var types=options.Values.Select(o=>(int)SharedCounterProtocol.Type((string)o["counterType"]!)).ToArray();
            if(Integer(spec["min"])!=1 || Integer(spec["max"])!=1 || types.Distinct().Count()!=types.Length)throw new InvalidDataException("Invalid counter-type selection");
            payload=new JObject{["minSel"]=1,["maxSel"]=1,["context"]="SelectionContext_Resolution",["optionContext"]="OptionContext_Resolution",["listType"]="SelectionListType_StaticSubset",["staticList"]="StaticList_CounterTypes",["ids"]=new JArray(types),["validationType"]="SelectionValidationType_NonRepeatable"};
            type="GREMessageType_SelectNReq";key="selectNReq";
        }
        else if(kind is "entities" or "cards-zone" or "cards-effect" or "sacrifice" or "discard-effect" or "look")
        {
            if((bool?)spec["repeats"]!=false)throw new NotSupportedException("Entity choice repetition is not mapped");
            int min=Integer(spec["min"]),max=Integer(spec["max"]);if(min<0 || max<min || max>options.Count)throw new InvalidDataException("Invalid entity bounds");
            payload=new JObject{["minSel"]=min,["maxSel"]=max,["context"]=kind=="discard-effect"?"SelectionContext_Discard":"SelectionContext_Resolution",["optionContext"]="OptionContext_Resolution",["listType"]="SelectionListType_Dynamic",["idType"]="IdType_InstanceId",["ids"]=new JArray(options.Values.Select(o=>NativeId(o,cardId,playerCount))),["validationType"]="SelectionValidationType_NonRepeatable"};
            type="GREMessageType_SelectNReq";key="selectNReq";
        }
        else if(kind=="order")
        {
            bool processingOrder=(string?)spec["destination"]=="None" && (bool?)spec["processingOrder"]==true;
            if(!processingOrder && (string?)spec["destination"]!="Library" && (string?)spec["destination"]!="Graveyard" && (string?)spec["destination"]!="Exile" && (string?)spec["destination"]!="Battlefield")throw new NotSupportedException("Unmapped ordering zone");
            payload=new JObject{["ids"]=new JArray(options.Values.Select(o=>NativeId(o,cardId,playerCount))),["orderingContext"]="OrderingContext_None"};type="GREMessageType_OrderReq";key="orderReq";
        }
        else throw new NotSupportedException("Native shared choice requires an explicit presentation binding: "+kind);
        // The shipped Unity workflow classifiers dereference ReqPrompt even
        // for instance-id choices. A parser-only replay accepts a null prompt,
        // but the original SelectNWorkflowTranslation cannot render it.
        if(type=="GREMessageType_SelectNReq" && payload["prompt"]==null)
            payload["prompt"]=SelectionPrompt(kind,spec,options);
        if(kind!="modes" && kind!="order" && spec["sourceForgeId"]!=null)payload["sourceId"]=cardId(Integer(spec["sourceForgeId"]));
        var message=new JObject{["type"]=type,["systemSeatIds"]=new JArray(1),["msgId"]=messageId,["gameStateId"]=stateId,["allowCancel"]=CanCancelX(spec)?"AllowCancel_Abort":"AllowCancel_No",[key]=payload};
        // BaseUserRequest.Prompt comes from the envelope; ReqPrompt comes from
        // SelectNReq. Both original UI paths need the same bound instruction.
        if(payload["prompt"] is JObject prompt)message["prompt"]=prompt.DeepClone();
        else if(kind=="order")message["prompt"]=Prompt((string?)spec["destination"] switch{"Graveyard"=>85,"Library"=>86,_=>42});
        else if(kind=="number" && (string?)spec["context"]=="announce-x")message["prompt"]=Prompt(51);
        else if(kind=="partition")message["prompt"]=Prompt((string?)spec["groups"]![1]=="bottom"?92:129);
        else if(kind=="piles")message["prompt"]=Prompt(165);
        else if(kind=="modes")message["prompt"]=Prompt(83);
        return message;
    }

    public static JArray Response(JObject decision,Func<int,int> cardId,ClientToGREMessage response,uint stateId,uint requestId,int playerCount=4)
    {
        if(response.GameStateId!=stateId || response.RespId!=requestId)throw new InvalidOperationException("Stale native shared-choice response");
        var spec=Spec(decision);var options=Options(spec);string kind=(string)spec["type"]!;
        var result=new JArray();
        if(kind=="piles" && response.Type==ClientMessageType.SelectNgroupResp)
        {
            var ids=response.SelectNGroupResp.Selectedgroupids;
            if(ids.Count!=1 || ids[0]>int.MaxValue || !options.ContainsKey((int)ids[0]))throw new InvalidOperationException("Select exactly one offered pile");
            result.Add(new JObject{["choiceId"]=(int)ids[0]});
        }
        else if(kind=="partition" && response.Type==ClientMessageType.GroupResp)
        {
            var expected=((JArray)spec["groups"]!).Select(v=>(string)v!).ToArray();var groups=response.GroupResp.Groups;
            // The shipped GroupRequest still copies this legacy field. Validate
            // the actual pinned handler's output even though protobuf marks it obsolete.
#pragma warning disable CS0612
            if(response.GroupResp.GroupType!=GroupType.Ordered || groups.Count!=expected.Length)throw new InvalidOperationException("Shared grouping type/count mismatch");
#pragma warning restore CS0612
            var native=options.ToDictionary(p=>NativeId(p.Value,cardId,playerCount),p=>p.Key);var seen=new HashSet<int>();
            for(int i=0;i<expected.Length;i++)
            {
                var zone=Group(expected[i]);var actual=groups[i];
                if("ZoneType_"+actual.ZoneType!=zone.Zone || "SubZoneType_"+actual.SubZoneType!=zone.Sub)throw new InvalidOperationException("Shared grouping zone mismatch");
                foreach(uint raw in actual.Ids)
                {
                    if(raw>int.MaxValue || !native.TryGetValue((int)raw,out int id) || !seen.Add(id))throw new InvalidOperationException("Duplicate or unoffered grouped object");
                    result.Add(new JObject{["choiceId"]=id,["group"]=expected[i]});
                }
            }
            if(seen.Count!=options.Count)throw new InvalidOperationException("Grouping omitted an offered object");
        }
        else if(kind=="number" && response.Type==ClientMessageType.NumericInputResp)
        {
            uint n=response.NumericInputResp.NumericInputValue;if(n>int.MaxValue || n<Integer(spec["min"]) || n>Integer(spec["max"]))throw new InvalidOperationException("Native number outside Forge bounds");
            result.Add(new JObject{["number"]=(int)n});
        }
        else if(kind=="confirm" && response.Type==ClientMessageType.OptionalActionResp)
        {
            var value=response.OptionalResp.Response;if(value!=OptionResponse.AllowYes && value!=OptionResponse.CancelNo)throw new InvalidOperationException("Unknown native confirmation");
            result.Add(new JObject{["accept"]=value==OptionResponse.AllowYes});
        }
        else if(kind=="modes" && response.Type==ClientMessageType.CastingTimeOptionsResp)
        {
            var choice=response.CastingTimeOptionsResp.CastingTimeOptionResp;
            if(choice==null || choice.CtoId!=1 || choice.CastingTimeOptionType!=CastingTimeOptionType.Modal || choice.ChooseModalResp==null)throw new InvalidOperationException("Native modal response is not the pending option");
            var native=options.ToDictionary(p=>Integer(p.Value["nativeAbilityId"]),p=>p.Key);var seen=new HashSet<int>();bool repeats=(bool)spec["repeats"]!;
            foreach(uint raw in choice.ChooseModalResp.GrpIds)
            {
                if(raw>int.MaxValue || !native.TryGetValue((int)raw,out int id) || !repeats && !seen.Add(id))throw new InvalidOperationException("Repeated or unoffered native mode");
                result.Add(new JObject{["choiceId"]=id});
            }
            if(result.Count<Integer(spec["min"]) || result.Count>Integer(spec["max"]))throw new InvalidOperationException("Native mode count outside Forge bounds");
        }
        else if(kind is "abilities" or "options" && response.Type==ClientMessageType.SelectNresp)
        {
            var values=options.ToArray();var seen=new HashSet<uint>();
            foreach(uint raw in response.SelectNResp.Ids){if(raw>=values.Length || !seen.Add(raw))throw new InvalidOperationException("Repeated or unoffered native ability-choice index");result.Add(new JObject{["choiceId"]=values[raw].Key});}
            if(result.Count<Integer(spec["min"]) || result.Count>Integer(spec["max"]))throw new InvalidOperationException("Native ability choice count differs from Forge");
        }
        else if(kind=="type" && response.Type==ClientMessageType.SelectNresp)
        {
            var native=options.ToDictionary(p=>(uint)Integer(p.Value["nativeTypeId"]),p=>p.Key);var seen=new HashSet<uint>();
            foreach(uint id in response.SelectNResp.Ids){if(!native.TryGetValue(id,out int choice) || !seen.Add(id))throw new InvalidOperationException("Type selection was not offered by Forge");result.Add(new JObject{["choiceId"]=choice});}
            if(result.Count<Integer(spec["min"]) || result.Count>Integer(spec["max"]))throw new InvalidOperationException("Type selection count differs from Forge");
        }
        else if(kind=="card-name" && response.Type==ClientMessageType.SelectNresp)
        {
            if(response.SelectNResp.Ids.Count!=1)throw new InvalidOperationException("Choose exactly one card name");
            uint title=response.SelectNResp.Ids[0];var match=options.SingleOrDefault(p=>(uint)Integer(p.Value["nativeTitleId"])==title);
            if(match.Value==null)throw new InvalidOperationException("Card name was not offered by Forge");result.Add(new JObject{["choiceId"]=match.Key});
        }
        else if(kind=="colors" && response.Type==ClientMessageType.SelectNresp)
        {
            var native=options.ToDictionary(p=>(uint)ColorType((string)p.Value["color"]!),p=>p.Key);var seen=new HashSet<uint>();
            foreach(uint raw in response.SelectNResp.Ids){if(!native.TryGetValue(raw,out int id) || !seen.Add(raw))throw new InvalidOperationException("Duplicate or unoffered native color");result.Add(new JObject{["choiceId"]=id});}
            if(result.Count<Integer(spec["min"]) || result.Count>Integer(spec["max"]))throw new InvalidOperationException("Native color count outside Forge bounds");
        }
        else if(kind=="counter-type" && response.Type==ClientMessageType.SelectNresp)
        {
            if(response.SelectNResp.Ids.Count!=1)throw new InvalidOperationException("Select exactly one offered counter type");
            uint raw=response.SelectNResp.Ids[0];
            var matches=options.Where(p=>(uint)SharedCounterProtocol.Type((string)p.Value["counterType"]!)==raw).ToArray();
            if(matches.Length!=1)throw new InvalidOperationException("Native counter type was not uniquely offered");result.Add(new JObject{["choiceId"]=matches[0].Key});
        }
        else if(kind is "entities" or "cards-zone" or "cards-effect" or "sacrifice" or "discard-effect" or "look" && response.Type==ClientMessageType.SelectNresp)
        {
            var native=options.ToDictionary(p=>NativeId(p.Value,cardId,playerCount),p=>p.Key);var seen=new HashSet<int>();
            foreach(uint raw in response.SelectNResp.Ids)
            {
                if(raw>int.MaxValue || !native.TryGetValue((int)raw,out int id) || !seen.Add(id))throw new InvalidOperationException("Duplicate or unoffered selected object");
                result.Add(new JObject{["choiceId"]=id});
            }
            if(result.Count<Integer(spec["min"]) || result.Count>Integer(spec["max"]))throw new InvalidOperationException("Native selection outside Forge bounds");
        }
        else if(kind=="order" && response.Type==ClientMessageType.OrderResp)
        {
            if(response.OrderResp.Ordering!=OrderingType.OrderAsIndicated)throw new NotSupportedException("An explicit ordering is required");
            var native=options.ToDictionary(p=>NativeId(p.Value,cardId,playerCount),p=>p.Key);var seen=new HashSet<int>();
            // Shipped OrderRequest.SubmitOrder reverses its displayed list;
            // this is undone here before returning Forge's movement order.
            foreach(uint raw in response.OrderResp.Ids.Reverse())
            {
                if(raw>int.MaxValue || !native.TryGetValue((int)raw,out int id) || !seen.Add(id))throw new InvalidOperationException("Duplicate or unoffered ordered object");
                result.Add(new JObject{["choiceId"]=id});
            }
            if(result.Count!=options.Count)throw new InvalidOperationException("Order must include every offered object");
        }
        else throw new NotSupportedException("Native response does not match shared choice "+kind);
        return result;
    }
}
