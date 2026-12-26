import java.io.*;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import forge.*;
import forge.ai.*;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.*;
import forge.game.ability.effects.RollDiceEffect.DieRollResult;
import forge.game.staticability.StaticAbility;
import forge.game.card.*;
import forge.game.player.*;
import forge.game.phase.PhaseType;
import forge.game.spellability.LandAbility;
import forge.game.spellability.SpellAbility;
import forge.game.mana.Mana;
import forge.game.combat.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import com.google.common.eventbus.Subscribe;
import forge.game.event.*;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.item.PaperCard;
import forge.model.FModel;

/** Local practice-match adapter; the installed Forge engine owns game rules. */
public final class ForgeLandEngine {
    static final Gson JSON = new Gson();
    static Path ipc;
    static RequestWakeup requestWakeup;
    // Wake on published requests, retaining timed stop checks and a polling fallback.
    static final class RequestWakeup implements AutoCloseable {
        WatchService watcher;
        RequestWakeup(Path directory) {
            try {
                watcher=directory.getFileSystem().newWatchService();
                directory.register(watcher,StandardWatchEventKinds.ENTRY_CREATE);
            } catch(IOException|UnsupportedOperationException ex) {
                close();System.err.println("Request notifications unavailable; retaining bounded polling: "+ex);
            }
        }
        void await(long milliseconds) throws InterruptedException {
            if(watcher==null){Thread.sleep(milliseconds);return;}
            WatchKey key=watcher.poll(milliseconds,java.util.concurrent.TimeUnit.MILLISECONDS);
            if(key!=null){key.pollEvents();if(!key.reset())close();}
        }
        public void close(){if(watcher!=null){try{watcher.close();}catch(IOException ignored){}watcher=null;}}
    }
    static Game game;
    static final class PresentedGame extends Game {
        PresentedGame(Iterable<RegisteredPlayer> players,GameRules rules,Match match){super(players,rules,match);}
        @Override public void addGlobalDamageHistory(CardDamageHistory history,org.apache.commons.lang3.tuple.Pair<Integer,Boolean> damage,Card source,GameEntity target){
            super.addGlobalDamageHistory(history,damage,source,target);
            // The pinned CardDamaged event excludes noncreatures. This original
            // post-prevention callback preserves amount/source without inferring damage from counters.
            if(target instanceof Card card && !card.isCreature())event(Map.of("kind","damage","sourceForgeId",source.getId(),"targetForgeId",card.getId(),"amount",damage.getLeft(),"combat",damage.getRight(),"markDamage",false));
        }
    }
    static Player local;
    static Player opponent; // Legacy duel alias; pod identities use the stable roster.
    static final List<Player> seatPlayers=new ArrayList<>();
    static final Map<Integer,Integer> seatMulligans=new HashMap<>();
    static final Map<Integer,Boolean> seatKept=new HashMap<>();

    // Each human callback binds its actor on the sole rules owner; views keep stable roster IDs.
    static boolean multiplayer;
    static final Thread rulesOwner=Thread.currentThread();
    static final Map<Integer,boolean[]> seatPreferences=new HashMap<>();
    static long viewRevision;
    static Player decisionOwner;
    static int inputSeat(){return multiplayer?seat(local):1;}
    static boolean requestOwner(JsonObject r){int who=r.get("seat").getAsInt();return who==inputSeat() || multiplayer && r.get("op").getAsString().equals("concede") && who>=1 && who<=2;}
    static final class HumanContext implements AutoCloseable {
        final Player beforeLocal=local,beforeOpponent=opponent,actor;
        final int beforeMulligans=mulligans,beforeOpponentMulligans=opponentMulligans;
        final boolean beforeOrder=autoOrderTriggers,beforeReplacement=autoChooseReplacementEffects;
        final boolean changed;
        HumanContext(Player p){
            actor=p;if(multiplayer && local!=null && seatPlayers.contains(p) && Thread.currentThread()!=rulesOwner)throw new IllegalStateException("Human callback outside the rules owner");changed=multiplayer && local!=null && p!=local && seatPlayers.contains(p);
            if(changed){seatMulligans.put(seat(local),mulligans);seatPreferences.put(seat(local),new boolean[]{autoOrderTriggers,autoChooseReplacementEffects});if(Thread.currentThread()!=rulesOwner)throw new IllegalStateException("Human callback outside the rules owner");boolean[] prefs=seatPreferences.getOrDefault(seat(p),new boolean[]{true,false});autoOrderTriggers=prefs[0];autoChooseReplacementEffects=prefs[1];local=p;opponent=seatPlayers.get(p==seatPlayers.get(0)?1:0);mulligans=seatMulligans.getOrDefault(seat(p),0);opponentMulligans=seatMulligans.getOrDefault(seat(opponent),0);}
        }
        public void close(){if(changed){seatPreferences.put(seat(actor),new boolean[]{autoOrderTriggers,autoChooseReplacementEffects});autoOrderTriggers=beforeOrder;autoChooseReplacementEffects=beforeReplacement;seatMulligans.put(seat(actor),mulligans);local=beforeLocal;opponent=beforeOpponent;mulligans=beforeMulligans;opponentMulligans=beforeOpponentMulligans;}}
    }
    static Map<String,Object> viewFor(int player){try(HumanContext ignored=new HumanContext(playerAtSeat(player))){return snapshot();}}
    static void publishState() throws Exception {
        publishState(null);
    }
    static void publishState(JsonElement boundaryState) throws Exception {
        if(multiplayer)viewRevision++;
        write(ipc.resolve("state.json"),!multiplayer && boundaryState!=null?boundaryState:snapshot());
        if(multiplayer)for(int role=1;role<=2;role++)write(ipc.resolve("state-"+role+".json"),viewFor(role));
    }

    static boolean commanderPod;
    static boolean podSpectating;
    static boolean tenPlayerPod;
    static int podSize=4, podAliveCount=-1;
    static final List<Card> podAttackRules=new ArrayList<>();
    static void installPodAttackRules(){
        if(!tenPlayerPod)return;
        // One identical format effect per owner survives elimination of any
        // particular player. The native Pramikon restriction owns legality.
        for(Player owner:seatPlayers){
            Card rule=new Card(game.nextCardId(),game);rule.setName("Ten-player attack-left format");rule.setOwner(owner);rule.setGamePieceType(forge.card.GamePieceType.EFFECT);rule.setChosenDirection(forge.game.Direction.Left);
            rule.setSVar("PodAlive",Integer.toString(podSize));
            rule.addStaticAbility("Mode$ CantAttack | EffectZone$ Command | DefenderNotNearestToYouInChosenDirection$ True | CheckSVar$ PodAlive | SVarCompare$ GE5");
            podAttackRules.add(rule);game.getAction().moveToCommand(rule,null);
        }
        refreshPodAttackRules();
    }
    static void refreshPodAttackRules(){
        if(!tenPlayerPod || podAttackRules.isEmpty())return;
        int alive=(int)seatPlayers.stream().filter(p->!p.hasLost()).count();if(alive==podAliveCount)return;
        podAliveCount=alive;for(Card rule:podAttackRules)rule.setSVar("PodAlive",Integer.toString(alive));
        event(Map.of("kind","pod-attack-policy","livingPlayers",alive,"attackLeft",alive>4));
    }
    static boolean zombieHorde;
    static HordeRules horde;
    static JsonArray podOpponentDecks;
    static int seatId(int forgePlayerId){for(int i=0;i<seatPlayers.size();i++)if(seatPlayers.get(i).getId()==forgePlayerId)return i+1;throw new IllegalArgumentException("Unknown Forge player id: "+forgePlayerId);}
    static int seat(Player p){return p==null?0:seatId(p.getId());}
    static Player playerAtSeat(int seat){if(seat<1 || seat>seatPlayers.size())throw new IllegalArgumentException("Player seat outside the stable roster");return seatPlayers.get(seat-1);}
    static List<Map<String,Object>> playerSnapshots(){
        List<Map<String,Object>> result=new ArrayList<>();
        for(Player p:seatPlayers){int id=seat(p);Map<String,Object> item=new LinkedHashMap<>();item.put("seat",id);item.put("name",p.getName());item.put("life",p.getLife());item.put("startingLifeTotal",p.getStartingLife());item.put("lost",p.hasLost());item.put("won",p.hasWon());item.put("lossReason",p.hasLost()?p.getOutcome().lossState.name():"");item.put("counters",counters(p));item.put("mulligans",p==local?mulligans:seatMulligans.getOrDefault(id,0));item.put("kept",seatKept.getOrDefault(id,false));item.put("commanders",p.getCommanders().stream().map(c->Map.of("forgeId",c.getId(),"name",c.getName())).toList());result.add(item);}return result;
    }
    static JsonObject currentRequest;
    static JsonObject decision;
    // Headless-only shared decision schema. The installed/native path is kept
    // separate until its original controls have rendered acceptance evidence.
    static JsonObject sharedChoice;
    static int discardCount;
    static final List<JsonObject> deferredSubmissions = new ArrayList<>();
    static PrintWriter journal;
    static String scenario="starter";
    static final Set<String> ADMITTED_CARDS=new LinkedHashSet<>();
    static final Set<String> MAPPED_OBJECTS=new LinkedHashSet<>();
    static final Set<String> BRAWL_COMMANDERS=new LinkedHashSet<>();
    static final Map<String,String> CARD_COLORS=new LinkedHashMap<>();
    static final Map<String,String> MANA_COLORS=new LinkedHashMap<>();
    static final Map<String,Set<String>> COLOR_IDENTITIES=new LinkedHashMap<>();
    static final Map<String,JsonObject> ABILITY_BINDINGS=new LinkedHashMap<>();
    static final Map<String,JsonObject> MODAL_BINDINGS=new LinkedHashMap<>();
    static final Map<String,JsonObject> GENERIC_CHOICE_BINDINGS=new LinkedHashMap<>();
    static final Map<String,Integer> CARD_NAME_IDS=new LinkedHashMap<>();
    static final Map<String,Integer> CARD_GROUP_IDS=new LinkedHashMap<>();
    static final Map<String,forge.card.ICardFace> CARD_NAME_FACES=new LinkedHashMap<>();
    static JsonObject TYPE_ENUM_IDS=new JsonObject();
    static boolean arenaBrawl,commanderMode;
    static boolean commanderGame(){return arenaBrawl || commanderMode;}
    static String unsupportedDecision="";
    static void loadAdmission(JsonObject manifest){
        CARD_NAME_IDS.clear();CARD_NAME_FACES.clear();CARD_GROUP_IDS.clear();
        TYPE_ENUM_IDS=manifest.has("typeEnumIds")?manifest.getAsJsonObject("typeEnumIds").deepCopy():new JsonObject();
        if(manifest.has("cardNameIds"))for(var entry:manifest.getAsJsonObject("cardNameIds").entrySet())CARD_NAME_IDS.put(entry.getKey(),entry.getValue().getAsInt());
        if(!manifest.has("admissionSchema") || manifest.get("admissionSchema").getAsInt()!=1)throw new IllegalArgumentException("Regenerate runtime card admission metadata for this engine");
        var next=new LinkedHashSet<String>();var mapped=new LinkedHashSet<String>();var commanders=new LinkedHashSet<String>();var colors=new LinkedHashMap<String,String>();var identities=new LinkedHashMap<String,Set<String>>();var bindings=new LinkedHashMap<String,JsonObject>();
        for(var entry:manifest.getAsJsonObject("cards").entrySet()){
            var card=entry.getValue().getAsJsonObject();
            if(!card.has("admitted") || !card.get("admitted").isJsonPrimitive() || !card.getAsJsonPrimitive("admitted").isBoolean())throw new IllegalArgumentException("Card admission must be explicit boolean: "+entry.getKey());
            if(!card.has("token") || !card.get("token").isJsonPrimitive() || !card.getAsJsonPrimitive("token").isBoolean())throw new IllegalArgumentException("Token identity must be an explicit boolean: "+entry.getKey());
            if(card.get("admitted").getAsBoolean() && !card.get("token").getAsBoolean())next.add(entry.getKey());
            if(card.get("admitted").getAsBoolean() || card.get("token").getAsBoolean() || card.has("facePresentation") && card.get("facePresentation").getAsBoolean() || card.has("emblemPresentation") && card.get("emblemPresentation").getAsBoolean())mapped.add(entry.getKey());
            if(card.has("commanderAdmitted")){
                if(!card.get("commanderAdmitted").isJsonPrimitive() || !card.getAsJsonPrimitive("commanderAdmitted").isBoolean())throw new IllegalArgumentException("Commander admission must be boolean");
                if(card.get("commanderAdmitted").getAsBoolean()){
                    if(card.get("token").getAsBoolean() || !card.getAsJsonArray("supertypes").contains(new JsonPrimitive("Legendary")))throw new IllegalArgumentException("Commander requires a legendary primary mapping");
                    commanders.add(entry.getKey());
                    mapped.add(entry.getKey());
                }
            }
            if(card.has("grpId") && card.get("grpId").isJsonPrimitive() && card.getAsJsonPrimitive("grpId").isNumber()){
                int group=card.get("grpId").getAsInt();if(group>0)CARD_GROUP_IDS.put(entry.getKey(),group);
            }
            if(card.has("color"))colors.put(entry.getKey(),card.get("color").getAsString());
            Set<String> identity=new LinkedHashSet<>();if(card.has("colorIdentity"))for(var c:card.getAsJsonArray("colorIdentity")){String value=c.getAsString();if(!Set.of("W","U","B","R","G").contains(value))throw new IllegalArgumentException("Unknown color identity symbol");identity.add(value);}identities.put(entry.getKey(),identity);
            if(card.has("abilityBindings"))bindings.put(entry.getKey(),card.getAsJsonObject("abilityBindings").deepCopy());
        }
        MODAL_BINDINGS.clear();
        GENERIC_CHOICE_BINDINGS.clear();for(var entry:manifest.getAsJsonObject("cards").entrySet())if(entry.getValue().getAsJsonObject().has("genericChoiceBinding"))GENERIC_CHOICE_BINDINGS.put(entry.getKey(),entry.getValue().getAsJsonObject().getAsJsonObject("genericChoiceBinding").deepCopy());
        for(var entry:manifest.getAsJsonObject("cards").entrySet())if(entry.getValue().getAsJsonObject().has("modalBinding"))MODAL_BINDINGS.put(entry.getKey(),entry.getValue().getAsJsonObject().getAsJsonObject("modalBinding").deepCopy());
        MANA_COLORS.clear();
        for(var entry:manifest.getAsJsonObject("cards").entrySet())if(entry.getValue().getAsJsonObject().has("manaColor"))MANA_COLORS.put(entry.getKey(),entry.getValue().getAsJsonObject().get("manaColor").getAsString());
        ADMITTED_CARDS.clear();ADMITTED_CARDS.addAll(next);
        MAPPED_OBJECTS.clear();MAPPED_OBJECTS.addAll(mapped);
        BRAWL_COMMANDERS.clear();BRAWL_COMMANDERS.addAll(commanders);CARD_COLORS.clear();CARD_COLORS.putAll(colors);
        COLOR_IDENTITIES.clear();COLOR_IDENTITIES.putAll(identities);ABILITY_BINDINGS.clear();ABILITY_BINDINGS.putAll(bindings);
    }
    static JsonObject localDeck,opponentDeck;
    static JsonObject fixtureConfig;
    static boolean warmResearch;
    static boolean researchAdmission;
    static boolean fullHumanChoices;
    static boolean autoOrderTriggers=true;
    static boolean autoChooseReplacementEffects=false;
    static void applyTurnPreferences(JsonObject settings){
        if(settings==null)return;
        for(String key:List.of("autoOrderTriggers","autoChooseReplacementEffects"))if(settings.has(key)){
            JsonElement value=settings.get(key);
            if(!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())throw new IllegalArgumentException("Turn preference must be boolean: "+key);
        }
        if(settings.has("autoOrderTriggers"))autoOrderTriggers=settings.get("autoOrderTriggers").getAsBoolean();
        if(settings.has("autoChooseReplacementEffects"))autoChooseReplacementEffects=settings.get("autoChooseReplacementEffects").getAsBoolean();
        if(multiplayer && local!=null)seatPreferences.put(seat(local),new boolean[]{autoOrderTriggers,autoChooseReplacementEffects});
    }
    static boolean researchOpponentAttackAll;
    static boolean researchOpponentBlockAll;
    static final Deque<String> researchOpponentSpellPlan=new ArrayDeque<>();
    static final List<String> researchCallbackAudit=new ArrayList<>();
    static boolean normalGame(){return multiplayer || zombieHorde || scenario.equals("opening-duel") || scenario.equals("spell-duel") || scenario.equals("trigger-duel") || scenario.equals("blue-duel") || scenario.equals("custom-duel") || scenario.equals("brawl-duel") || scenario.equals("commander-duel") || scenario.equals("commander-pod") || scenario.equals("commander-ten-pod");}
    /** Solo Horde format rules; all card resolution, damage and movement remain Forge-owned. */
    static final class HordeRules {
        static final int SURVIVOR_STARTING_LIFE=40;
        static final int DECK_SIZE=500;
        static final String TOKEN="token:b_2_2_zombie";
        static final Map<String,Integer> DECK=Map.ofEntries(
            Map.entry(TOKEN,300),Map.entry("Champion of the Perished",12),Map.entry("Undead Augur",8),Map.entry("Headless Rider",8),
            Map.entry("Death Baron",10),Map.entry("Lord of the Accursed",10),Map.entry("Diregraf Captain",8),Map.entry("Bladestitched Skaab",8),
            Map.entry("Diregraf Colossus",8),Map.entry("Wayward Servant",10),Map.entry("Gray Merchant of Asphodel",6),
            Map.entry("Stitcher's Supplier",8),Map.entry("Undead Butler",8),Map.entry("Mire Triton",6),
            Map.entry("Gravedigger",8),Map.entry("Ghoulraiser",8),Map.entry("Rise from the Grave",8),Map.entry("Diregraf Rebirth",6),
            Map.entry("Rise of the Dark Realms",4),Map.entry("Mikaeus, the Unhallowed",4),
            Map.entry("Liliana's Mastery",8),Map.entry("Necroduality",4),Map.entry("Open the Graves",4),Map.entry("Army of the Damned",4),
            Map.entry("Geralf's Messenger",6),Map.entry("Accursed Marauder",6),Map.entry("Skinrender",6),
            Map.entry("Murder",4),Map.entry("Go for the Throat",4),Map.entry("Archghoul of Thraben",6));
        static final Set<String> FIXTURE_CARDS=Set.of("Scathe Zombies","Those Who Serve","Lazotep Behemoth","Walking Corpse","Phyrexian Rager","Phyrexian Gargantua","Rotting Mastodon");
        static final Set<String> ENGINES=Set.of("Champion of the Perished","Undead Augur","Headless Rider","Diregraf Captain","Diregraf Colossus","Wayward Servant","Archghoul of Thraben","Necroduality","Open the Graves","Mikaeus, the Unhallowed");
        static final Set<String> LORDS=Set.of("Death Baron","Lord of the Accursed","Bladestitched Skaab","Liliana's Mastery");
        static final Set<String> REVIVAL=Set.of("Gravedigger","Ghoulraiser","Rise from the Grave","Diregraf Rebirth","Rise of the Dark Realms");
        static final Set<String> REMOVAL=Set.of("Murder","Go for the Throat");
        final Set<Integer> physicalCards=new HashSet<>();
        final Set<Integer> attempted=new HashSet<>();
        Card ruleEffect;int survivorsTurns,waves,lastWaveTurn=-1,initialCards,damageMilled,preparationTurns=3;boolean prepared,initialized,finished;
        forge.item.PaperToken sourceToken;PaperCard physicalPrinting;int initialTokenCards;
        Deck deck(){
            if(!fullHumanChoices || !MAPPED_OBJECTS.contains(TOKEN))throw new IllegalArgumentException("Horde needs the original mapped Zombie token and full human controls");
            sourceToken=Objects.requireNonNull(StaticData.instance().getAllTokens().getToken("b_2_2_zombie"));
            physicalPrinting=new PaperCard(sourceToken.getRules(),sourceToken.getEdition(),forge.card.CardRarity.Common);
            List<String> pool=new ArrayList<>();
            for(var row:DECK.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList())for(int i=0;i<row.getValue();i++)pool.add(row.getKey());
            if(pool.size()!=DECK_SIZE)throw new IllegalStateException("Horde production deck must contain exactly "+DECK_SIZE+" cards");
            Collections.shuffle(pool,forge.util.MyRandom.getRandom());
            if(fixtureConfig!=null && fixtureConfig.has("hordeFixturePool")){
                if(!researchAdmission)throw new IllegalArgumentException("Horde initial-order fixtures are research-only");
                var values=fixtureConfig.getAsJsonArray("hordeFixturePool");if(values.isEmpty() || values.size()>DECK_SIZE)throw new IllegalArgumentException("Bounded initial Horde order required");
                pool.clear();for(var value:values)pool.add(value.getAsString());
            }
            Deck deck=new Deck("500-card Zombie Legion Horde");
            for(String name:pool){
                if(name.equals(TOKEN))deck.getMain().add(physicalPrinting,1);
                else{if((!DECK.containsKey(name) && !(researchAdmission && FIXTURE_CARDS.contains(name))) || !ADMITTED_CARDS.contains(name))throw new IllegalArgumentException("Horde card lacks existing Arena admission: "+name);deck.getMain().add(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),1);}
            }
            initialCards=pool.size();initialTokenCards=(int)pool.stream().filter(TOKEN::equals).count();return deck;
        }
        boolean physicalToken(Card c){return physicalCards.contains(c.getId());}

        void initialize(){
            if(initialized)return;initialized=true;
            // Count the initial survivor turn as preparation turn one. Commander
            // tax and cost reductions do not change this initial land-drop budget.
            if(commanderGame())preparationTurns=Math.max(1,local.getCardsIn(ZoneType.Command).stream().filter(Card::isRealCommander).mapToInt(Card::getCMC).max().orElse(3));
            if(opponent.getCardsIn(ZoneType.Library).size()!=initialCards)throw new IllegalStateException("Actual Horde library differs from the constructed initial deck");
            for(Card c:opponent.getCardsIn(ZoneType.Library)){if(c.getPaperCard().equals(physicalPrinting))physicalCards.add(c.getId());if(physicalToken(c)){c.setGamePieceType(forge.card.GamePieceType.CARD);c.setTokenCard(true);c.setImageKey(sourceToken.getImageKey(false));}}
            if(physicalCards.size()!=initialTokenCards)throw new IllegalStateException("Physical Horde token-card identities were not conserved during deck creation");
            ruleEffect=new Card(game.nextCardId(),game);ruleEffect.setName("Zombie Horde format rules");ruleEffect.setOwner(opponent);ruleEffect.setGamePieceType(forge.card.GamePieceType.EFFECT);
            ruleEffect.addReplacementEffect(forge.game.replacement.ReplacementHandler.parseReplacement("Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ You | Layer$ CantHappen",ruleEffect,true));
            ruleEffect.addReplacementEffect(forge.game.replacement.ReplacementHandler.parseReplacement("Event$ BeginPhase | ActiveZones$ Command | ValidPlayer$ You | Phase$ Draw | Skip$ True",ruleEffect,true));
            ruleEffect.addStaticAbility("Mode$ Continuous | EffectZone$ Command | Affected$ Creature.YouCtrl | AddKeyword$ Haste | Description$ Horde creatures have haste.");
            ruleEffect.addStaticAbility("Mode$ Continuous | EffectZone$ Command | Affected$ You | SetMaxHandSize$ Unlimited | Description$ Horde cards returned to hand wait for the next wave.");
            game.getAction().moveToCommand(ruleEffect,null);opponentKept=true;seatKept.put(2,true);
            event(Map.of("kind","horde-initialized","cards",initialCards,"preparationTurns",preparationTurns,"survivorLife",local.getStartingLife()));
        }
        void turn(forge.game.event.GameEventTurnBegan e){
            if(e.turnOwner().getId()==local.getId()){
                survivorsTurns++;
                if(!prepared){prepared=true;for(int i=1;i<preparationTurns;i++)game.getPhaseHandler().addExtraTurn(local);}
            }
        }
        void damage(forge.game.event.GameEventPlayerDamaged e){
            if(e.target().getId()!=opponent.getId() || e.amount()<=0)return;
            int before=opponent.getCardsIn(ZoneType.Library).size();
            // The owned Player.mill implementation requires an actual root
            // ability and MillEffect supplies its simultaneous-zone bookkeeping.
            // Resolve the declared format rule through that original effect.
            var prior=opponent.getCardsIn(ZoneType.Library).stream().map(Card::getId).toList();
            try{
                var mill=forge.game.ability.AbilityFactory.getAbility("DB$ Mill | Defined$ You | NumCards$ "+e.amount(),ruleEffect);
                mill.setActivatingPlayer(opponent);forge.game.ability.AbilityUtils.resolve(mill);
            }catch(RuntimeException error){unsupportedDecision="Horde damage-to-mill rule failed: "+error;throw error;}
            var remaining=opponent.getCardsIn(ZoneType.Library).stream().map(Card::getId).collect(java.util.stream.Collectors.toSet());
            var milled=prior.stream().filter(id->!remaining.contains(id)).toList();damageMilled+=milled.size();
            event(Map.of("kind","horde-damage-mill","damage",e.amount(),"milled",milled,"before",before,"remaining",remaining.size()));
        }
        boolean victory(){
            if(!initialized || finished || game.isGameOver() || game.getAge()!=GameStage.Play || !game.getStack().isEmpty() || game.getStack().isResolving())return false;
            if(!opponent.getCardsIn(ZoneType.Library).isEmpty() || !opponent.getCardsIn(ZoneType.Hand).isEmpty() || !opponent.getCardsIn(ZoneType.Battlefield).isEmpty())return false;
            finished=true;game.getAction().exileEffect(ruleEffect);
            if(!opponent.loseConditionMet(GameLossReason.SpellEffect,"Zombie Horde exhausted"))throw new IllegalStateException("Horde completion did not reach its actual Forge outcome");
            game.getAction().checkGameOverCondition();event(Map.of("kind","horde-defeated","waves",waves));return true;
        }
        List<SpellAbility> choose(){
            if(victory() || game.isGameOver())return null;
            if(game.getPhaseHandler().getPlayerTurn()!=opponent || game.getPhaseHandler().getPhase()!=PhaseType.MAIN1 || !game.getStack().isEmpty())return null;
            int turn=game.getPhaseHandler().getTurn();
            if(turn!=lastWaveTurn){
                lastWaveTurn=turn;attempted.clear();waves++;List<Integer> revealed=new ArrayList<>();
                while(!opponent.getCardsIn(ZoneType.Library).isEmpty()){
                    Card c=opponent.getCardsIn(ZoneType.Library).getFirst();boolean token=physicalToken(c);revealed.add(c.getId());game.getAction().moveToHand(c,null);if(!token)break;
                }
                event(Map.of("kind","horde-wave","wave",waves,"turn",turn,"revealed",revealed,"remaining",opponent.getCardsIn(ZoneType.Library).size()));
            }
            SpellAbility best=null;int bestScore=Integer.MIN_VALUE;
            for(Card c:opponent.getCardsIn(ZoneType.Hand))if(!attempted.contains(c.getId())){
                var spell=c.getFirstSpellAbility();if(spell==null || !spell.isSpell())throw new UnsupportedOperationException("Horde card has no real spell: "+c.getName());
                spell.setActivatingPlayer(opponent);if(!usefulTargets(spell))continue;
                int score=priority(c);if(best==null || score>bestScore){best=spell;bestScore=score;}
            }
            if(best!=null){
                attempted.add(best.getHostCard().getId());
                event(Map.of("kind","horde-plan","sourceForgeId",best.getHostCard().getId(),"name",best.getHostCard().getName(),"priority",bestScore,"wave",waves,"policy","public-state-synergy-v1"));
                // Resolve each real spell before reconsidering the next one, so
                // lords/engines apply to arrivals and revival sees fresh deaths.
                return List.of(best);
            }
            // Defer uncastable cards until all useful wave spells have resolved.
            // Discarding only then preserves the existing exhausted-Horde rule.
            for(Card c:new ArrayList<>(opponent.getCardsIn(ZoneType.Hand)))if(attempted.add(c.getId())){
                game.getAction().moveToGraveyard(c,null);
                event(Map.of("kind","horde-uncastable-discard","sourceForgeId",c.getId(),"name",c.getName(),"reason","no-useful-legal-targets","wave",waves));
            }
            return null;
        }
        boolean usefulTargets(SpellAbility spell){
            for(SpellAbility part=spell;part!=null;part=part.getSubAbility())if(part.usesTargeting() && part.getMinTargets()>0 && part.getTargetRestrictions().getNumCandidates(part)<part.getMinTargets())return false;
            if(REMOVAL.contains(spell.getHostCard().getName()))return local.getCreaturesInPlay().stream().anyMatch(spell::canTarget);
            return true;
        }
        int priority(Card c){
            // This policy sees only its own hand and public battlefield/graves.
            String name=c.getName();int dead=(int)opponent.getCardsIn(ZoneType.Graveyard).stream().filter(Card::isCreature).count();
            if(REMOVAL.contains(name))return 120+local.getCreaturesInPlay().stream().mapToInt(Card::getNetPower).max().orElse(0);
            if(ENGINES.contains(name))return 110;
            if(LORDS.contains(name))return 100;
            if(name.equals("Rise of the Dark Realms"))return dead>1?105+Math.min(dead,20):5;
            if(REVIVAL.contains(name))return dead>0?90:10;
            if(name.equals("Gray Merchant of Asphodel"))return 20;
            if(name.equals("Skinrender") || name.equals("Accursed Marauder"))return local.getCreaturesInPlay().isEmpty()?15:125;
            return physicalToken(c)?40:60;
        }
        boolean cast(PlayerController controller,SpellAbility spell){
            int id=spell.getHostCard().getId();
            for(SpellAbility part=spell;part!=null;part=part.getSubAbility())if(part.usesTargeting() && part.getMinTargets()>0 && part.getTargetRestrictions().getNumCandidates(part)<part.getMinTargets()){
                // Explicit Horde variant: a revealed spell with no legal targets
                // is discarded, rather than trapping the exhausted Horde in hand.
                game.getAction().moveToGraveyard(spell.getHostCard(),spell);
                event(Map.of("kind","horde-uncastable-discard","sourceForgeId",id,"name",spell.getHostCard().getName(),"reason","no-legal-targets","wave",waves));return true;
            }
            // The Horde wave is a format play effect: its permanent spells may
            // share a stack, as original PlayEffect casts do. Other restrictions
            // and actual response-stack resolution remain Forge-owned.
            spell.setCastFromPlayEffect(true);PlaySpellAbility.playSaWithoutPayingManaCost(controller,spell,true);
            boolean onStack=false;for(var entry:game.getStack())if(entry.isSpell() && entry.getSourceCard().getId()==id)onStack=true;
            if(!onStack)throw new UnsupportedOperationException("Horde spell did not enter the real response stack: "+spell.getHostCard().getName());
            event(Map.of("kind","horde-free-cast","sourceForgeId",id,"wave",waves));return true;
        }
        Map<String,Object> state(){var value=new LinkedHashMap<String,Object>(Map.of("solo",true,"initialCards",initialCards,"remainingCards",opponent.getCardsIn(ZoneType.Library).size(),"wave",waves,"survivorTurns",survivorsTurns,"preparationTurnsRemaining",Math.max(0,preparationTurns-survivorsTurns),"damageMilled",damageMilled,"hasLifeTotal",false,"finished",finished,"initialized",initialized));value.put("preparationTurns",preparationTurns);value.put("rulesEffectForgeId",ruleEffect==null?0:ruleEffect.getId());value.put("aiPolicy","public-state-synergy-v1");return value;}
        @SuppressWarnings("unchecked") void presentation(Card c,Map<String,Object> value){
            var grants=(List<Map<String,Object>>)value.get("keywordGrants");
            if(grants!=null && ruleEffect!=null)for(int i=0;i<grants.size();i++){
                var grant=grants.get(i);
                if(((Number)grant.get("sourceForgeId")).intValue()==ruleEffect.getId() && grant.get("keyword").equals("Haste")){
                    var tagged=new LinkedHashMap<String,Object>(grant);tagged.put("sourceKind","horde-format-rule");tagged.put("sourceSeat",2);grants.set(i,tagged);
                }
            }
            if(physicalToken(c))value.put("hordePhysicalTokenCard",true);
        }
    }
    static void validateDeck(JsonObject deck){
        if(deck==null || !deck.has("cards") || !deck.get("cards").isJsonArray())throw new IllegalArgumentException("Imported deck requires a cards array");
        boolean brawl=deck.has("format") && Set.of("arena-brawl","commander-40").contains(deck.get("format").getAsString());
        if(deck.has("format") && !brawl)throw new IllegalArgumentException("Unknown imported deck format");
        String commander="";
        if(brawl){
            if(!deck.has("commander") || !deck.get("commander").isJsonObject())throw new IllegalArgumentException("Brawl requires one commander object");
            var c=deck.getAsJsonObject("commander");commander=c.get("name").getAsString();
            if(!BRAWL_COMMANDERS.contains(commander) || !c.get("count").isJsonPrimitive() || !c.getAsJsonPrimitive("count").isNumber() || !c.get("count").getAsString().equals("1"))throw new IllegalArgumentException("Unverified or invalid Brawl commander");
        }else if(deck.has("commander"))throw new IllegalArgumentException("Commander requires a commander deck format");
        int total=0;Set<String> names=new HashSet<>();
        for(JsonElement item:deck.getAsJsonArray("cards")){
            JsonObject entry=item.getAsJsonObject();String name=entry.get("name").getAsString();
            if(!ADMITTED_CARDS.contains(name) || !names.add(name))throw new IllegalArgumentException("Unmapped or duplicate imported card: "+name);
            if(!entry.get("count").isJsonPrimitive() || !entry.getAsJsonPrimitive("count").isNumber())throw new IllegalArgumentException("Imported card count must be a number");
            String count=entry.get("count").getAsString();if(!count.matches("[1-9][0-9]{0,2}"))throw new IllegalArgumentException("Invalid imported card count");
            total+=Integer.parseInt(count);
            if(brawl){
                if(name.equals(commander))throw new IllegalArgumentException("Commander duplicated in main deck");
                if(Integer.parseInt(count)!=1 && !Set.of("Plains","Island","Swamp","Mountain","Forest").contains(name))throw new IllegalArgumentException("Brawl nonbasic cards must be singleton");
                if(!COLOR_IDENTITIES.get(commander).containsAll(COLOR_IDENTITIES.get(name)))throw new IllegalArgumentException("Outside admitted commander color identity: "+name);
            }
        }
        if(total<40 || total>250)throw new IllegalArgumentException("Imported practice deck must contain 40 to 250 cards");
        if(brawl && total!=99)throw new IllegalArgumentException("Arena Brawl requires exactly 99 main cards plus one commander");
    }
    static boolean aiDuel(){return scenario.equals("duel") || scenario.equals("mixed-duel") || scenario.startsWith("counter-ready") || normalGame();}
    static int mulligans;
    static Long randomSeed;
    static String startingPlayerPolicy="coin-toss";
    static int startingSeat;
    static boolean opponentKept;
    static int opponentMulligans;
    static boolean targetCancelled;
    static boolean humanPaymentCancelled;
    static int targetSourceId,targetSourceAbilityId,targetMinimum,targetMaximum;
    static JsonObject targetSourceContext;
    static java.util.function.Function<JsonArray,JsonArray> targetOptionRefresh;
    static boolean mandatoryTriggerTarget;
    static int actionProbeDepth;
    static final Map<String,Map<String,Object>> unavailableActions=new LinkedHashMap<>();
    static <T> T probeAction(Card card,String action,Supplier<T> query){
        if(!researchAdmission)return query.get();
        String previous=unsupportedDecision;actionProbeDepth++;
        try{return query.get();}
        catch(UnsupportedOperationException error){
            unavailableActions.put(action+":"+card.getId(),Map.of("forgeId",card.getId(),"name",card.getName(),"action",action,"reason",error.getMessage()==null?error.toString():error.getMessage()));
            return null;
        }finally{actionProbeDepth--;unsupportedDecision=previous;}
    }
    static int damageSourceId,damageTotal;
    static boolean damageCanCancel;
    static String damagePolicy="combat";
    static int commanderDecisionId;
    static String commanderDecisionZone;
    static String orderDecisionZone;
    static final Map<Integer,List<Integer>> spellTargets=new HashMap<>();
    static final Map<String,String> failedPlays=new HashMap<>();
    static class StopRequested extends RuntimeException {}
    static String phaseName(){return game.getPhaseHandler().getPhase()==null?"PREGAME":game.getPhaseHandler().getPhase().name();}
    static final List<Map<String,Object>> events=new ArrayList<>();static long eventId;
    static final ThreadLocal<List<Boolean>> physicalCoinTosses=ThreadLocal.withInitial(ArrayList::new);
    static final StackWalker coinCaller=StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    static int observeCoinBits(int bits){
        // shortcut: pinned CountingRandom sign-bit path, revalidate when changing Forge/JDK.
        if(game!=null && game.getStack().isResolving() && actionProbeDepth==0){
            var caller=coinCaller.walk(frames->frames.skip(3).limit(2).toList());
            if(caller.size()==2 && caller.get(0).getDeclaringClass()==Random.class && caller.get(0).getMethodName().equals("nextBoolean")
                && caller.get(1).getClassName().equals("forge.game.ability.effects.FlipCoinEffect") && caller.get(1).getMethodName().equals("flipCoin"))
                physicalCoinTosses.get().add(bits<0);
        }
        return bits;
    }
    static final class CoinRandom extends Random {
        private static final long serialVersionUID=1L;
        CoinRandom(long seed){super(seed);}
        @Override public int nextInt(){return observeCoinBits(super.nextInt());}
    }
    static final class CoinSecureRandom extends java.security.SecureRandom {
        private static final long serialVersionUID=1L;
        @Override public int nextInt(){return observeCoinBits(super.nextInt());}
    }

    static final List<Map<String,Object>> researchTrace=new ArrayList<>();static long researchTraceId;
    static void researchEvent(Map<String,Object> values){
        if(!researchAdmission)return;
        if(researchTrace.size()>=16384){unsupportedDecision="Research trace capacity exceeded; evidence would be incomplete";return;}
        Map<String,Object> row=new LinkedHashMap<>(values);row.put("ordinal",++researchTraceId);row.put("phase",phaseName());row.put("turn",game.getPhaseHandler().getTurn());
        var top=game.getStack().peek();row.put("sourceStackForgeId",game.getStack().isResolving() && top!=null?(top.isSpell()?top.getSourceCard().getId():-1-top.getId()):0);
        researchTrace.add(row);
    }
    static void event(Map<String,Object> values){Map<String,Object> e=new LinkedHashMap<>(values);e.put("id",++eventId);e.put("phase",phaseName());events.add(e);if(events.size()>2048)events.remove(0);}
    static String counterKey(CounterType type){return type instanceof CounterEnumType known?known.name():fullHumanChoices?type.getName():"unmapped:"+type.getName();}
    static List<Map<String,Object>> counters(GameEntity entity){
        List<Map<String,Object>> values=new ArrayList<>();
        for(var entry:entity.getCounters().entrySet())values.add(Map.of("type",counterKey(entry.getElement()),"label",entry.getElement().getName(),"count",entry.getCount()));
        values.sort(Comparator.comparing(v->v.get("type").toString()));return values;
    }
    static int resolvingSource(){var top=game.getStack().peek();return game.getStack().isResolving() && top!=null?(top.isSpell()?top.getSourceCard().getId():-1-top.getId()):0;}
    static final Map<String,Integer> keywordLayerIds=new LinkedHashMap<>(),keywordLayerSources=new LinkedHashMap<>();
    static String keywordLayerKey(Card card,long timestamp,long staticId,int ordinal){return card.getId()+":"+timestamp+":"+staticId+":"+ordinal;}
    static void rememberKeywordLayer(String key,int source){
        keywordLayerSources.compute(key,(k,prior)->prior==null || prior==0?source:prior);
        if(!keywordLayerIds.containsKey(key)){if(keywordLayerIds.size()>=100000)throw new UnsupportedOperationException("Keyword layer evidence bound exceeded");keywordLayerIds.put(key,keywordLayerIds.size()+1);}
    }
    static int keywordPresentationSource(Card source){
        if(horde!=null && horde.ruleEffect!=null && source.getId()==horde.ruleEffect.getId())return source.getId();
        Set<Integer> seen=new HashSet<>();int original=source.getId();
        while(fullHumanChoices && source.isImmutable() && !source.isEmblem()){
            if(!seen.add(source.getId()) || seen.size()>16)return 0;
            Card parent=source.getEffectSource();if(parent==null && source.getEffectSourceAbility()!=null)parent=source.getEffectSourceAbility().getHostCard();
            if(parent==null)return 0;source=parent;
        }
        if(source.getId()!=original && researchAdmission)researchEffectOrigins.putIfAbsent(original,source.getId());
        return source.getId();
    }
    static final Map<Integer,Integer> researchEffectOrigins=new LinkedHashMap<>();
    static int keywordLayerSource(long staticId,int resolving){
        if(staticId!=0)for(Card source:game.getCardsInGame())for(var ability:source.getStaticAbilities())if(ability.getId()==staticId)return keywordPresentationSource(source);
        return resolving;
    }
    static void rememberKeywordSources(Card card){
        var resolving=game.getStack().isResolving()?game.getStack().peek():null;
        rememberKeywordSources(card,resolving==null?0:keywordPresentationSource(resolving.getSourceCard()));
    }
    static void rememberKeywordSources(Card card,int resolving){
        if(!researchAdmission)return;
        for(var cell:card.getChangedCardKeywords().cellSet()){
            var change=cell.getValue();int defaultSource=keywordLayerSource(cell.getColumnKey(),resolving);
            if(change.isRemoveAllKeywords() || !change.getRemoveKeywords().isEmpty() || !change.getRemovedKeywordInstances().isEmpty())rememberKeywordLayer(keywordLayerKey(card,cell.getRowKey(),cell.getColumnKey(),-1),defaultSource);
            int ordinal=0;for(var keyword:change.getKeywords()){
                String key=keywordLayerKey(card,cell.getRowKey(),cell.getColumnKey(),ordinal++);
                int source=keyword.getStatic()!=null?keywordPresentationSource(keyword.getStatic().getHostCard()):defaultSource;
                // Flashback's cast-cost marker is created outside resolution.
                if(source==0 && keyword.getKeyword()==forge.game.keyword.Keyword.FLASHBACK && card.isInZone(ZoneType.Stack) && card.getCastSA()!=null && card.getCastSA().isFlashback())source=keywordPresentationSource(card);
                rememberKeywordLayer(key,source);
            }
        }
    }
    static void keywordPresentation(Card card,Map<String,Object> result){
        if(!researchAdmission)return;rememberKeywordSources(card);
        List<Map<String,Object>> grants=new ArrayList<>(),removals=new ArrayList<>();List<String> gaps=new ArrayList<>();var active=card.getKeywords();
        if(!card.getChangedCardKeywordsByText().isEmpty())gaps.add("Text-modified keyword layers need explicit native reconstruction");
        for(var cell:card.getChangedCardKeywords().cellSet()){
            var change=cell.getValue();
            if(change.isRemoveAllKeywords() || !change.getRemoveKeywords().isEmpty() || !change.getRemovedKeywordInstances().isEmpty()){
                String key=keywordLayerKey(card,cell.getRowKey(),cell.getColumnKey(),-1);int source=keywordLayerSources.get(key);Set<String> removed=new LinkedHashSet<>(change.getRemoveKeywords());for(var keyword:change.getRemovedKeywordInstances())removed.add(keyword.getOriginal());
                if(source==0)gaps.add("Keyword removal lacks an observed source");
                else removals.add(Map.of("layerId",keywordLayerIds.get(key),"sourceForgeId",source,"all",change.isRemoveAllKeywords(),"keywords",new ArrayList<>(removed),"timestamp",cell.getRowKey()));
            }
            int ordinal=0;for(var keyword:change.getKeywords()){
                String key=keywordLayerKey(card,cell.getRowKey(),cell.getColumnKey(),ordinal++);if(!active.contains(keyword))continue;
                int source=keywordLayerSources.get(key);if(source==0){gaps.add("Keyword grant lacks an observed resolving source: "+keyword.getOriginal());continue;}
                grants.add(Map.of("layerId",keywordLayerIds.get(key),"sourceForgeId",source,"keyword",keyword.getOriginal(),"timestamp",cell.getRowKey()));
            }
        }
        grants.sort(Comparator.comparingLong(v->((Number)v.get("timestamp")).longValue()));removals.sort(Comparator.comparingLong(v->((Number)v.get("timestamp")).longValue()));result.put("keywordGrants",grants);result.put("keywordRemovals",removals);result.put("keywordPresentationGaps",gaps);
    }
    public static class EventRecorder {
        @Subscribe public void hordeStarted(GameEventGameStarted e){if(horde!=null)try{horde.initialize();}catch(RuntimeException error){unsupportedDecision="Horde initialization failed: "+error;throw error;}}
        @Subscribe public void podStarted(GameEventGameStarted e){installPodAttackRules();}
        @Subscribe public void podRosterChanged(GameEvent e){refreshPodAttackRules();}
        @Subscribe public void coinFlipped(GameEventFlipCoin e){
            if(e.startingToss())return;
            List<Boolean> tosses=new ArrayList<>(physicalCoinTosses.get());physicalCoinTosses.get().clear();
            Player flipper=game.getPlayers().stream().filter(p->p.getId()==e.flipper().getId()).findFirst().orElseThrow();
            int expected=forge.game.staticability.StaticAbilityFlipCoinMod.getFlipMultiplier(flipper);
            Boolean fixed=forge.game.staticability.StaticAbilityFlipCoinMod.fixedResult(flipper);
            if(tosses.isEmpty() && fixed!=null)tosses=new ArrayList<>(Collections.nCopies(expected,fixed));
            if(tosses.size()!=expected || !tosses.contains(e.heads()))unsupportedDecision="Physical coin toss capture differs from the native replacement count or kept result";
            event(Map.of("kind","coin-flip","seat",seatId(e.flipper().getId()),"heads",e.heads(),"tosses",List.copyOf(tosses),"fixedTosses",fixed!=null,"sourceStackForgeId",resolvingSource()));
        }
        @Subscribe public void hordeTurn(GameEventTurnBegan e){if(horde!=null)horde.turn(e);}
        @Subscribe public void characteristics(GameEventCardStatsChanged e){if(researchAdmission)for(CardView view:e.cards())for(Card card:game.getCardsInGame())if(card.getId()==view.getId()){rememberKeywordSources(card);break;}}
        @Subscribe public void attachment(GameEventCardAttachment e){
            Map<String,Object> value=new LinkedHashMap<>();value.put("kind","attachment-change");value.put("sourceForgeId",e.equipment().getId());
            attachmentEndpoint(value,"from",e.oldEntity());attachmentEndpoint(value,"to",e.newTarget());event(value);
        }
        @Subscribe public void cardCounters(GameEventCardCounters e){
            if(e.type()==null){if(currentRequest!=null)unsupportedDecision="Aggregate card counter reset needs explicit event reconstruction";return;}
            event(Map.of("kind","counter-change","targetForgeId",e.card().getId(),"counterType",counterKey(e.type()),"before",e.oldValue(),"after",e.newValue(),"sourceStackForgeId",resolvingSource()));
        }
        @Subscribe public void playerCounters(GameEventPlayerCounters e){
            if(e.type()==null){if(currentRequest!=null)unsupportedDecision="Aggregate player counter reset needs explicit event reconstruction";return;}
            // The pinned Player.setCounters constructor passes old total and
            // new total; the event's field named amount is not a delta.
            event(Map.of("kind","counter-change","targetSeat",seatId(e.receiver().getId()),"counterType",counterKey(e.type()),"before",e.oldValue(),"after",e.amount(),"sourceStackForgeId",resolvingSource()));
        }
        @Subscribe public void resolved(GameEventSpellResolved e){
            // TokenEffectBase adds temporary keywords after moveToPlay without
            // a stats-change event. Observe those layers at the original
            // resolution event while its actual source is still available.
            if(researchAdmission && !e.hasFizzled()){
                int id=e.spell().getHostCard().getId(),source=0;
                for(Card card:game.getCardsInGame())if(card.getId()==id){source=keywordPresentationSource(card);break;}
                if(source!=0)for(Card card:game.getCardsInGame())rememberKeywordSources(card,source);
            }
            researchEvent(Map.of("kind","spell-resolved","sourceForgeId",e.spell().getHostCard().getId(),"hasFizzled",e.hasFizzled()));
        }
        @Subscribe public void sacrificed(GameEventCardSacrificed e){event(Map.of("kind","sacrificed","sourceForgeId",e.card().getId()));}
        @Subscribe public void zoneChanged(GameEventCardChangeZone e){
            if(e.from()!=null && e.to()!=null)researchEvent(Map.of("kind","zone-change","forgeId",e.card().getId(),"ownerSeat",seatId(e.card().getOwner().getId()),"from",e.from().zoneType().name(),"to",e.to().zoneType().name()));
            var top=game.getStack().peek();
            if(e.from()==null || e.to()==null || e.from().zoneType()!=ZoneType.Stack || !game.getStack().isResolving() || top==null || top.getSpellAbility().getApi()!=forge.game.ability.ApiType.Counter)return;
            for(SpellAbility target:top.getTargetChoices().getTargetSpells())if(target.getHostCard().getId()==e.card().getId())event(Map.of("kind","countered","sourceForgeId",top.getSourceCard().getId(),"targetForgeId",e.card().getId()));
        }
        @Subscribe public void lifeChanged(GameEventPlayerLivesChanged e){
            researchEvent(Map.of("kind","life-change","targetSeat",seatId(e.player().getId()),"before",e.oldLives(),"after",e.newLives()));
            if(e.newLives()<=e.oldLives())return;
            var top=game.getStack().peek();
            int source=game.getStack().isResolving() && top!=null?(top.isSpell()?top.getSourceCard().getId():-1-top.getId()):0;
            event(Map.of("kind","life-gain","targetSeat",seatId(e.player().getId()),"amount",e.newLives()-e.oldLives(),"sourceStackForgeId",source));
        }
        @Subscribe public void spellCast(GameEventSpellAbilityCast e){
            List<Integer> targets=new ArrayList<>();if(e.si()!=null && e.si().getTargetCards()!=null)for(CardView c:e.si().getTargetCards())targets.add(c.getId());
            spellTargets.put(e.sa().getHostCard().getId(),List.copyOf(targets));
        }
        @Subscribe public void playerDamage(GameEventPlayerDamaged e){if(horde!=null)horde.damage(e);event(Map.of("kind","damage","sourceForgeId",e.source().getId(),"targetSeat",seatId(e.target().getId()),"amount",e.amount(),"combat",e.combat()));}
        @Subscribe public void cardDamage(GameEventCardDamaged e){
            // This Forge event omits the combat flag. Ordinary spell/ability
            // damage occurs synchronously while the stack is resolving;
            // supported creature combat occurs outside resolution in a damage
            // step. Never infer damage kind from one hardcoded card name.
            boolean combat;
            if(game.getStack().isResolving())combat=false;
            else if(Set.of("COMBAT_FIRST_STRIKE_DAMAGE","COMBAT_DAMAGE").contains(phaseName()))combat=true;
            else {unsupportedDecision="Unmapped card damage outside resolving stack or combat damage step";throw new UnsupportedOperationException(unsupportedDecision);}
            event(Map.of("kind","damage","sourceForgeId",e.source().getId(),"targetForgeId",e.card().getId(),"amount",e.amount(),"combat",combat));
        }
    }
    static void attachmentEndpoint(Map<String,Object> values,String prefix,GameEntityView entity){
        if(entity instanceof CardView card)values.put(prefix+"ForgeId",card.getId());
        else if(entity instanceof PlayerView player)values.put(prefix+"Seat",seatId(player.getId()));
        else if(entity!=null)throw new UnsupportedOperationException("Unknown attachment event endpoint");
    }
    static final String SESSION = UUID.randomUUID().toString();
    static final IdentityHashMap<Mana,Integer> manaIds = new IdentityHashMap<>();
    static int nextManaId=1;
    static java.lang.reflect.Method priorityChecks;
    static final Map<String,JsonObject> requestBodies = new HashMap<>();
    static final ResponseArchive acceptedRequests = new ResponseArchive(()->ipc.resolve("completed-responses"));

    // Keep replay answers, not every historical full-board object graph, in memory.
    static final class ResponseArchive {
        static final Gson CODEC=new GsonBuilder().serializeNulls().create();
        final Supplier<Path> root;
        final Map<String,byte[]> hashes=new HashMap<>();
        ResponseArchive(Supplier<Path> root){this.root=root;}
        Path path(String id) throws Exception {
            if(!id.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalArgumentException("Invalid completed request ID");
            // Request IDs are case-sensitive even on Windows filesystems.
            String file=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(id.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return root.get().resolve(file+".json.gz");
        }
        void put(String id,JsonObject reply) throws Exception {
            Path target=path(id);Files.createDirectories(target.getParent());
            var bytes=new java.io.ByteArrayOutputStream();
            try(var gzip=new java.util.zip.GZIPOutputStream(bytes)){gzip.write(CODEC.toJson(reply).getBytes(java.nio.charset.StandardCharsets.UTF_8));}
            byte[] payload=bytes.toByteArray();hashes.put(id,java.security.MessageDigest.getInstance("SHA-256").digest(payload));
            writeBytes(target,payload);
        }
        JsonObject get(String id) throws Exception {
            Path target=path(id);byte[] expected=hashes.get(id);if(expected==null)return null;
            byte[] payload=Files.readAllBytes(target);
            if(!java.security.MessageDigest.isEqual(expected,java.security.MessageDigest.getInstance("SHA-256").digest(payload)))throw new IOException("Completed response archive changed");
            try(var gzip=new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(payload));var reader=new java.io.InputStreamReader(gzip,java.nio.charset.StandardCharsets.UTF_8)){
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        }
    }

    static void write(Path path, Object value) throws Exception {
        writeBytes(path,JSON.toJson(value).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    static void writeBytes(Path path,byte[] value) throws Exception {
        Path temp = path.resolveSibling(path.getFileName()+".tmp");
        Files.write(temp,value);
        for(int attempt=0;;attempt++){
            try{Files.move(temp,path,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);break;}
            catch(java.nio.file.FileSystemException ex){if(attempt>=99)throw ex;Thread.sleep(10);}
        }
    }
    static void retireFile(Path path) throws Exception {
        for(int attempt=0;;attempt++){
            try{Files.deleteIfExists(path);return;}
            catch(java.nio.file.FileSystemException ex){if(attempt>=99)throw ex;Thread.sleep(10);}
        }
    }
    static boolean auditedFixedLandMana(Card card){
        if(!card.isLand() || !MANA_COLORS.containsKey(card.getName()) || card.getManaAbilities().size()!=1)return false;
        SpellAbility mana=card.getManaAbilities().get(0);var costs=mana.getPayCosts();
        String produced=mana.getParam("Produced"),amount=mana.getParamOrDefault("Amount","1");
        String color=produced==null?null:Map.of("W","White","U","Blue","B","Black","R","Red","G","Green","C","Colorless").get(produced);
        return mana.getApi()==forge.game.ability.ApiType.Mana && "1".equals(amount) && color!=null && color.equals(MANA_COLORS.get(card.getName())) && costs!=null && costs.getCostParts().size()==1 && costs.getCostParts().get(0) instanceof forge.game.cost.CostTap;
    }
    // Human cost decisions are separate from availability estimation and auto-tap.
    // Forge still owns cost adjustment, payment, rollback and stack insertion.
    static <T> List<T> optionChoice(String prompt,List<T> offered,int minimum,int maximum,java.util.function.Function<T,String> label,SpellAbility source){
        JsonObject context=choiceSource(source);context.addProperty("nativePromptId",23);
        if(!offered.isEmpty() && offered.get(0) instanceof forge.game.spellability.OptionalCostValue)context.addProperty("context","optional-costs");
        Map<T,String> labels=new IdentityHashMap<>();Map<String,Integer> frequencies=new HashMap<>();
        for(T value:offered)frequencies.merge(label.apply(value),1,Integer::sum);
        int ordinal=0;for(T value:offered){String text=label.apply(value);labels.put(value,frequencies.get(text)>1?text+" (option "+(++ordinal)+")":text);}
        return selectChoice("options",prompt,offered,minimum,maximum,false,value->{JsonObject o=new JsonObject();o.addProperty("label",labels.get(value));return o;},context);
    }
    static <T> List<T> sourceOrderChoice(String prompt,List<T> offered,java.util.function.Function<T,Card> host,java.util.function.Function<T,String> description){
        JsonObject context=choiceSource(null);context.addProperty("nativePromptId",23);
        if(!offered.isEmpty() && offered.get(0) instanceof forge.game.replacement.ReplacementEffect)context.addProperty("context","replacement-order");
        return selectChoice("options",prompt,offered,1,1,false,value->{
            JsonObject option=new JsonObject();Card card=host.apply(value);String name=card.getName();
            long sameName=offered.stream().filter(other->host.apply(other).getName().equals(name)).count();
            option.addProperty("label",name+(sameName>1?" (#"+(offered.indexOf(value)+1)+")":""));
            option.addProperty("description",description.apply(value));option.addProperty("effectSourceForgeId",card.getId());return option;
        },context);
    }
    static boolean automaticManaCost(SpellAbility mana){
        if(mana.getPayCosts()==null)return false;
        for(var part:mana.getPayCosts().getCostParts()){
            if(part instanceof forge.game.cost.CostTap)continue;
            if(part instanceof forge.game.cost.CostPartMana p && p.getMana().isZero())continue;
            // A positive life payment needs the player's confirmation. Keep
            // free alternatives eligible for automatic planning. If none pay
            // the spell, the usual human source picker handles the real cost.
            if(part instanceof forge.game.cost.CostPayLife && "0".equals(part.getAmount()))continue;
            if(part instanceof forge.game.cost.CostSacrifice && part.payCostFromSource())continue;
            return false;
        }
        return true;
    }
    static List<SpellAbility> availableManaAbilities(){
        List<SpellAbility> offered=new ArrayList<>();
        for(Card card:local.getCardsIn(ZoneType.Battlefield))for(SpellAbility a:card.getManaAbilities()){
            a.setActivatingPlayer(local);if(!a.canPlay() || a.getPayCosts()==null)continue;
            boolean possible=true;for(var cost:a.getPayCosts().getCostParts())if(!cost.canPay(a,local,false)){possible=false;break;}
            if(possible)offered.add(a);
        }
        return offered;
    }
    // Ask the pinned Forge planner for its exact proposed abilities before
    // paying anything. Merely owning a Tower must not force manual payment.
    @SuppressWarnings("unchecked")
    static List<SpellAbility> automaticPaymentPlan(forge.game.mana.ManaCostBeingPaid cost,SpellAbility source,boolean effect){
        List<SpellAbility> suppressed=new ArrayList<>();
        try{
            // Filter only this read-only planning pass. Restore before paying so
            // selected sacrifice abilities remain available for manual payment.
            for(Card card:local.getCardsIn(ZoneType.Battlefield))for(SpellAbility mana:card.getManaAbilities())
                if(!mana.isSuppressed() && !automaticManaCost(mana)){mana.setSuppressed(true);suppressed.add(mana);}
            var method=ComputerUtilMana.class.getDeclaredMethod("payManaCost",forge.game.mana.ManaCostBeingPaid.class,SpellAbility.class,Player.class,boolean.class,boolean.class,boolean.class);
            method.setAccessible(true);
            var plan=(List<SpellAbility>)method.invoke(null,new forge.game.mana.ManaCostBeingPaid(cost),source,local,true,true,effect);
            return plan!=null && plan.stream().allMatch(ForgeLandEngine::automaticManaCost)?plan:null;
        }catch(ReflectiveOperationException error){throw new UnsupportedOperationException("Pinned Forge mana planner unavailable",error);}
        finally{for(SpellAbility mana:suppressed)mana.setSuppressed(false);}
    }
    static boolean payAutomaticPlan(List<SpellAbility> plan,forge.game.mana.ManaCostBeingPaid cost,SpellAbility source,boolean effect){
        forge.ai.AiCardMemory.clearMemorySet(local,forge.ai.AiCardMemory.MemorySet.PAYS_TAP_COST);
        forge.ai.AiCardMemory.clearMemorySet(local,forge.ai.AiCardMemory.MemorySet.PAYS_SAC_COST);
        // The daily planner checks already committed sources. Never count the
        // candidate itself or the still unspent suffix of the proposed plan.
        List<SpellAbility> paidSoFar=new ArrayList<>();
        for(SpellAbility mana:plan){
            if(local.getManaPool().payManaCostFromPool(cost,source,false,source.getPayingMana()))return true;
            if(!automaticManaCost(mana) || !mana.canPlay())return false;
            var shards=new ArrayList<>(cost.getUnpaidShards());
            shards.sort(Comparator.comparing(shard->shard.isGeneric()));
            SpellAbility selected=null;
            for(var shard:shards){
                selected=ComputerUtilMana.chooseManaAbility(cost,source,local,shard,new ArrayList<>(List.of(mana)),true,paidSoFar);
                if(selected!=null)break;
            }
            // Forge still chooses colors, validates/pays source costs and
            // resolves mana abilities; execute only the validated safe plan.
            if(selected!=mana)return false;
            var payment=new forge.game.cost.CostPayment(mana.getPayCosts(),mana);
            if(!payment.payComputerCosts(new forge.ai.AiCostDecision(local,mana,effect,true)))return false;
            game.getStack().addAndUnfreeze(mana);
            local.getManaPool().payManaFromAbility(source,cost,mana);
            paidSoFar.add(mana);
        }
        return local.getManaPool().payManaCostFromPool(cost,source,false,source.getPayingMana());
    }
    static boolean payHumanMana(forge.game.mana.ManaCostBeingPaid cost,SpellAbility source,boolean effect,forge.game.mana.ManaConversionMatrix conversion){
        if(cost.isPaid())return true;
        int lifeToPay=0;boolean phyrexianPaid=false,declinedLife=false;
        var symbols=new ArrayList<>(cost.getUnpaidShards());
        symbols.removeIf(shard->!shard.isPhyrexian() && !(shard==forge.card.mana.ManaCostShard.BLACK && local.hasKeyword("PayLifeInsteadOf:B")));
        for(int index=0;index<symbols.size();index++){
            var shard=symbols.get(index);
            boolean phyrexian=shard.isPhyrexian();
            boolean offeredLife=local.canPayLife(lifeToPay+2,effect,source);
            boolean life=offeredLife && booleanChoice(source,"Pay 2 life instead of "+shard+" for "+source.getHostCard().getName()+"?",phyrexian?"phyrexian-payment":"life-payment",2,shard.getColorMask(),lifeToPay,index+1,symbols.size());
            declinedLife|=offeredLife && !life;
            if(life){cost.decreaseShard(shard,1);phyrexianPaid|=phyrexian;lifeToPay+=2;}
            else if(phyrexian){cost.decreaseShard(shard,1);cost.increaseShard(forge.card.mana.ManaCostShard.parseNonGeneric(shard.toShortString().replace("/P","").replace("P","")),1);}
        }
        if(!cost.isPaid() && !payHumanManaRemainder(cost,source,effect,conversion)){humanPaymentCancelled|=declinedLife;return false;}
        // Original InputPayManaOfCostPayment commits accumulated life only in
        // done(); canceling an incomplete payment must not consume that life.
        if(lifeToPay>0){if(!local.canPayLife(lifeToPay,effect,source))return false;local.payLife(lifeToPay,source,effect);}
        if(phyrexianPaid)source.setSpendPhyrexianMana(true);
        return true;
    }
    // A wrong fixed-color tap can strand the only source of the last
    // required color. Ask Forge after applying mana conversions. Leave
    // mixed costs, conditional sources and nonlands to the full picker.
    static List<SpellAbility> landPaymentSources(List<SpellAbility> offered,forge.game.mana.ManaCostBeingPaid cost){
        if(offered.size()<2 || cost.getUnpaidShards().size()!=1)return offered;
        List<SpellAbility> useful=new ArrayList<>();
        boolean life=false;
        for(SpellAbility ability:offered){
            String produced=ability.getParam("Produced");
            if(!ability.getHostCard().isLand() || !SIMPLE_MANA_PARAMS.containsAll(ability.getMapParams().keySet())
                || !ability.getPayCosts().hasTapCost() || printedManaMask(ability,false)==0)return offered;
            for(var part:ability.getPayCosts().getCostParts()){
                if(part instanceof forge.game.cost.CostTap)continue;
                if(!(part instanceof forge.game.cost.CostPayLife))return offered;
                life=true;
            }
            if(cost.isAnyPartPayableWith(forge.card.mana.ManaAtom.fromName(produced),local.getManaPool()))useful.add(ability);
        }
        return life && !useful.isEmpty()?useful:offered;
    }
    // If the entire choice is *which copy* of a land to tap, put the input
    // on the actual permanent. Do not collapse two abilities on one source,
    // different costs/colors, or any action whose output depends on a choice.
    static List<SpellAbility> chooseManaSource(SpellAbility source,List<SpellAbility> offered){
        String question="Choose a mana source for "+source.getHostCard().getName();
        if(offered.size()>1){
            var lands=new HashSet<Integer>();
            int sameMana=0,sameLife=-1;
            String name=offered.get(0).getHostCard().getName();
            for(var action:offered){
                Card land=action.getHostCard();
                if(!land.isLand() || !name.equals(land.getName()) || !land.isInZone(ZoneType.Battlefield) ||
                    land.getController()!=local || land.isFaceDown() || land.isTapped())break;
                int life=printedTapLife(action),mana=life>0?printedManaMask(action,false):fixedLandOffer(action);
                if(Integer.bitCount(mana)!=1 || sameMana!=0 && (mana!=sameMana || life!=sameLife))break;
                sameMana=mana;sameLife=life;
                if(!lands.add(land.getId()))break;
            }
            if(lands.size()==offered.size()){
                JsonObject context=choiceSource(source);
                context.addProperty("context","tap-cost");
                context.addProperty("sourceManaMask",sameMana);
                context.addProperty("sourceLifeCost",sameLife);
                return selectChoice("cards-effect",question,offered,1,1,false,a->{
                    JsonObject option=new JsonObject();
                    option.addProperty("forgeId",a.getHostCard().getId());option.addProperty("entityKind","card");
                    option.addProperty("label",a.getHostCard().getName());option.addProperty("privateToSeat",inputSeat());
                    option.addProperty("identityVisible",true);return option;
                },context);
            }
        }
        return optionChoice(question,offered,1,1,a->a.getHostCard().getName()+" #"+a.getHostCard().getId()+": "+a.toString(),source);
    }
    static boolean basicFloatingX(forge.game.mana.ManaCostBeingPaid cost,SpellAbility source,List<SpellAbility> offered){
        Integer x=source.getXManaCostPaid();
        if(x==null || x<=0 || offered.isEmpty() || local.getManaPool().totalMana()==0 || source.usesTargeting()
            || !source.getHostCard().isPermanent() || source.getOptionalCosts().iterator().hasNext() || !source.getOptionalKeywords().isEmpty())return false;
        var printed=source.getHostCard().getOriginalManaCost();
        if(printed.getGenericCost()!=0 || printed.countX()==0 || cost.getGenericManaAmount()!=(long)x*printed.countX())return false;
        for(var shard:printed)if(shard!=forge.card.mana.ManaCostShard.X)return false;
        for(var shard:cost.getDistinctShards())if(!shard.isGeneric())return false;
        for(Mana m:local.getManaPool())if(m.isRestricted() || m.getSourceCard()==null || !m.getSourceCard().isBasicLand())return false;
        for(SpellAbility a:offered)if(!a.getHostCard().isBasicLand() || fixedLandOffer(a)==0)return false;
        for(Card c:game.getCardsIn(List.of(ZoneType.Battlefield,ZoneType.Command))){
            for(var t:c.getTriggers())if(t.getMode()==forge.game.trigger.TriggerType.TapsForMana || t.getMode()==forge.game.trigger.TriggerType.ManaAdded)return false;
            for(var r:c.getReplacementEffects())if(r.getMode()==forge.game.replacement.ReplacementType.ProduceMana)return false;
        }
        return true;
    }
    static boolean payHumanManaRemainder(forge.game.mana.ManaCostBeingPaid cost,SpellAbility source,boolean effect,forge.game.mana.ManaConversionMatrix conversion){
        if(cost.isPaid())return true;
        List<SpellAbility> offered=availableManaAbilities();
        // AI auto-pay must not choose a K'rrik life option the human declined.
        boolean blackLifeDeclined=local.hasKeyword("PayLifeInsteadOf:B") && cost.getUnpaidShards(forge.card.mana.ManaCostShard.BLACK)>0;
        if(!blackLifeDeclined && offered.stream().allMatch(ForgeLandEngine::automaticManaCost)){
            researchCallbackAudit.add("explicit-auto-tap-policy-fixed-source-costs");
            // Forge may return newly tapped sources' mana in place of the original
            // floating lots on failure. Test the adjusted cost first in this case.
            if(!effect && source!=null && source==announcingHandSpell && basicFloatingX(cost,source,offered)){
                researchCallbackAudit.add("checked-basic-floating-x");
                if(!ComputerUtilMana.canPayManaCost(cost,source,local,effect)){
                    unpaidHandSpellX=source.getXManaCostPaid();
                    return false;
                }
            }
            boolean paid=ComputerUtilMana.payManaCost(cost,source,local,effect);
            // This is a real refused payment, not a prediction from available lands.
            if(!paid && !cost.isPaid() && !effect && source!=null && source==announcingHandSpell)
                unpaidHandSpellX=source.getXManaCostPaid();
            return paid;
        }
        List<SpellAbility> automaticPlan=automaticPaymentPlan(cost,source,effect);
        if(automaticPlan!=null){
            researchCallbackAudit.add("explicit-auto-tap-validated-payment-plan");
            return payAutomaticPlan(automaticPlan,cost,source,effect);
        }
        // A creature sacrifice or another selected cost is never delegated to
        // auto-tap. Activate the player's chosen source through Forge's human path.
        local.getManaPool().restoreColorReplacements();
        if(conversion!=null)local.getManaPool().applyCardMatrix(conversion);
        if(source.getMayPlayOption()!=null)source.getMayPlayOption().applyManaConvert(local.getManaPool());
        if(source.hasParam("ManaConversion"))forge.game.ability.AbilityUtils.applyManaColorConversion(local.getManaPool(),source.getParam("ManaConversion"));
        forge.game.staticability.StaticAbilityManaConvert.manaConvert(local.getManaPool(),local,source.getHostCard(),source);
        for(int step=0;step<256;step++){
            if(local.getManaPool().payManaCostFromPool(cost,source,false,source.getPayingMana()))return true;
            offered=landPaymentSources(availableManaAbilities(),cost);
            if(offered.isEmpty()){
                return false;
            }
            List<SpellAbility> selected=chooseManaSource(source,offered);
            SpellAbility mana=selected.get(0);
            // When a paid tap is the last source for a single shard, keep
            // Forge's confirmation and avoid colors that cannot pay the spell.
            int payable=0;
            if(offered.size()==1 && cost.getUnpaidShards().size()==1 && mana.getHostCard().isLand() && manaLandPayment(mana)
                && "Any".equals(mana.getParam("Produced")) && printedManaMask(mana,true)!=0
                && SIMPLE_MANA_PARAMS.containsAll(mana.getMapParams().keySet()) && mana.getManaPart()!=null
                && (mana.getManaPart().getExpressChoice()==null || mana.getManaPart().getExpressChoice().isEmpty()))
                for(byte color:forge.card.MagicColor.WUBRG)if(cost.isAnyPartPayableWith(color,local.getManaPool()))payable|=color;
            boolean hint=Integer.bitCount(payable)==1;
            if(hint)mana.setManaExpressChoice(forge.card.ColorSet.fromMask(payable));
            try{if(!forge.game.player.PlaySpellAbility.playSpellAbility(local.getController(),local,mana))return false;}
            finally{if(hint)mana.getManaPart().clearExpressChoice();}
        }
        throw new UnsupportedOperationException("Mana payment exceeded its bounded activation count");
    }
    static class HumanPayments extends forge.game.cost.CostDecisionMakerBase {
        HumanPayments(Player p,SpellAbility ability,boolean effect){super(p,effect,ability,ability.getHostCard());}
        @Override public boolean paysRightAfterDecision(){return true;}
        private forge.game.cost.PaymentDecision cards(forge.game.cost.CostPart cost,Iterable<Card> offered,int n,String instruction){
            List<Card> choices=new ArrayList<>();for(Card c:offered)choices.add(c);
            if(n<0 || n>choices.size())return null;
            if(n==0)return forge.game.cost.PaymentDecision.card(new CardCollection());
            JsonObject context=choiceSource(ability);
            if(cost instanceof forge.game.cost.CostDiscard)context.addProperty("context","discard-cost");
            else if(cost instanceof forge.game.cost.CostSacrifice)context.addProperty("context","sacrifice-cost");
            else if(cost instanceof forge.game.cost.CostReturn)context.addProperty("context","return-cost");
            else if(cost instanceof forge.game.cost.CostTapType)context.addProperty("context","tap-cost");
            else if(cost instanceof forge.game.cost.CostExile)context.addProperty("context","exile-cost");
            else if(cost instanceof forge.game.cost.CostReveal)context.addProperty("context","reveal-cost");
            List<Card> picked=selectChoice("cards-effect",instruction,choices,n,n,false,c->{JsonObject o=new JsonObject();o.addProperty("forgeId",c.getId());o.addProperty("label",c.getName());o.addProperty("entityKind","card");o.addProperty("privateToSeat",inputSeat());o.addProperty("identityVisible",true);return o;},context);
            return forge.game.cost.PaymentDecision.card(picked);
        }
        private CardCollection valid(Iterable<Card> cards,forge.game.cost.CostPart cost){return CardLists.getValidCards(cards,cost.getType().split(";"),player,source,ability);}
        private forge.game.cost.PaymentDecision decide(forge.game.cost.CostPart cost){
            if(!multiplayer || player==local)return decideForActor(cost);
            try(HumanContext ignored=new HumanContext(player)){return decideForActor(cost);}
        }
        private forge.game.cost.PaymentDecision decideForActor(forge.game.cost.CostPart cost){
            if(!cost.canPay(ability,player,isEffect()))return null;
            if(cost instanceof forge.game.cost.CostRemoveStoredRoll stored){
                if("All".equals(cost.getAmount()))return forge.game.cost.PaymentDecision.number(1);
                var rolls=source.getStoredRolls();
                if(rolls==null || rolls.isEmpty())return null;
                if(stored.getValidResult()!=null){
                    int n=Integer.parseInt(stored.getValidResult());
                    return rolls.contains(n)?forge.game.cost.PaymentDecision.number(n):null;
                }
                var offered=forge.game.ability.effects.RollDiceEffect.getResultsList(rolls,6,source.getController());
                var chosen=player.getController().chooseRollToModify(offered);
                return chosen==null?null:forge.game.cost.PaymentDecision.number(chosen.getModifiedValue());
            }
            if(cost instanceof forge.game.cost.CostTap || cost instanceof forge.game.cost.CostUntap)return forge.game.cost.PaymentDecision.number(1);
            if(cost instanceof forge.game.cost.CostPartMana)return forge.game.cost.PaymentDecision.number(0);
            if(cost instanceof forge.game.cost.CostPromiseGift gift){
                // The earlier optional-cost decision already chose to gift.
                // Match HumanCostDecision: this selects only its recipient.
                Player recipient=player.getController().chooseSingleEntityForEffect(gift.getPotentialPlayers(player,ability),null,ability,"Choose an opponent to promise a gift",false,null,null);
                return recipient==null?null:forge.game.cost.PaymentDecision.players(List.of(recipient));
            }
            if(cost instanceof forge.game.cost.CostSacrifice){
                if(cost.payCostFromSource())return forge.game.cost.PaymentDecision.card(source);
                CardCollection candidates=valid(CardLists.filter(player.getCardsIn(ZoneType.Battlefield),CardPredicates.canBeSacrificedBy(ability,isEffect())),cost);
                int count=cost.getAmount().equals("All")?candidates.size():cost.getAbilityAmount(ability);
                return cards(cost,candidates,count,"Sacrifice "+count+" permanent(s) to pay for "+source.getName());
            }
            if(cost instanceof forge.game.cost.CostDiscard){
                if(cost.payCostFromSource())return forge.game.cost.PaymentDecision.card(source);
                if(cost.getType().equals("Hand")){
                    if(!(ability.getPayCosts()!=null && ability.getPayCosts().isMandatory()) && !booleanChoice(ability,"Discard your hand for "+source.getName()+"?","discard-hand-payment"))return null;
                    CardCollectionView hand=player.getCardsIn(ZoneType.Hand);if(hand.size()>1)hand=player.getController().orderMoveToZoneList(hand,ZoneType.Graveyard,ability);
                    return forge.game.cost.PaymentDecision.card(hand);
                }
                CardCollection candidates=cost.getType().equals("Hand")?new CardCollection(player.getCardsIn(ZoneType.Hand)):valid(player.getCardsIn(ZoneType.Hand),cost);
                int count=cost.getAmount().equals("All")?candidates.size():cost.getAbilityAmount(ability);
                return cards(cost,candidates,count,"Discard "+count+" card(s) to pay for "+source.getName());
            }
            if(cost instanceof forge.game.cost.CostExile exile){
                Card only=cost.payCostFromSource()?source:cost.getType().equals("OriginalHost")?ability.getOriginalHost():null;
                if(only!=null){
                    if(!only.canExiledBy(ability,isEffect()) || !exile.from.contains(only.getZone().getZoneType()))return null;
                    return ability.getPayCosts()!=null && ability.getPayCosts().isMandatory() || booleanChoice(ability,"Exile "+only.getName()+" to pay this cost?","exile-payment")?forge.game.cost.PaymentDecision.card(only):null;
                }
                if(cost.getType().contains("FromTopGrave") || cost.getType().contains("+with"))throw new UnsupportedOperationException("Exile payment needs its combined card constraint: "+cost.getType());
                CardCollection pool=new CardCollection(exile.zoneRestriction==1?player.getCardsIn(exile.from):game.getCardsIn(exile.from));
                CardCollection candidates=CardLists.filter(cost.getType().equals("All")?pool:valid(pool,cost),CardPredicates.canExiledBy(ability,isEffect()));
                int n=cost.getType().equals("All")?candidates.size():cost.getAbilityAmount(ability);
                return cards(cost,candidates,n,"Exile "+n+" card(s) to pay for "+source.getName());
            }
            if(cost instanceof forge.game.cost.CostReturn){
                if(cost.payCostFromSource())return ability.getPayCosts()!=null && ability.getPayCosts().isMandatory() || booleanChoice(ability,"Return "+source.getName()+" to hand to pay this cost?","return-payment")?forge.game.cost.PaymentDecision.card(source):null;
                return cards(cost,valid(player.getCardsIn(ZoneType.Battlefield),cost),cost.getAbilityAmount(ability),"Return permanents to hand to pay for "+source.getName());
            }
            if(cost instanceof forge.game.cost.CostReveal reveal){
                if(cost.payCostFromSource())return forge.game.cost.PaymentDecision.card(source);
                if(cost.getType().equals("Hand"))return forge.game.cost.PaymentDecision.card(player.getCardsIn(ZoneType.Hand));
                if(cost.getType().equals("SameColor"))throw new UnsupportedOperationException("Reveal payment needs a shared-color card group constraint");
                return cards(cost,valid(player.getCardsIn(reveal.getRevealFrom()),cost),cost.getAbilityAmount(ability),"Reveal cards to pay for "+source.getName());
            }
            if(cost instanceof forge.game.cost.CostPayLife){
                int n=cost.getAbilityAmount(ability);
                if(!player.canPayLife(n,isEffect(),ability))return null;
                if(n==0 || ability.getPayCosts()!=null && ability.getPayCosts().isMandatory() || booleanChoice(ability,"Pay "+n+" life for "+source.getName()+"?","life-payment",n))return forge.game.cost.PaymentDecision.number(n);
                // Declining a cost for a land activation or a mana ability
                // is an intentional cancellation. Declined ETB payments still
                // resolve their replacement normally.
                if(!isEffect() && ability.isActivatedAbility() && (ability.isManaAbility() || source.isLand()))humanPaymentCancelled=true;
                return null;
            }
            if(cost instanceof forge.game.cost.CostPayEnergy){
                // Original HumanCostDecision returns the chosen amount; the
                // original CostPayEnergy.payAsDecided spends it (and owns the
                // rollback). Availability probes must never spend counters.
                int n=cost.getAbilityAmount(ability);
                if(!player.canPayEnergy(n))return null;
                return n==0 || booleanChoice(ability,"Pay "+n+" energy for "+source.getName()+"?","energy-payment",n)?forge.game.cost.PaymentDecision.number(n):null;
            }
            if(cost instanceof forge.game.cost.CostTapType){
                CardCollection candidates=valid(player.getCardsIn(ZoneType.Battlefield),cost);
                candidates=CardLists.filter(candidates,ability.isCrew()?CardPredicates.CAN_CREW:CardPredicates.CAN_TAP);
                return cards(cost,candidates,cost.getAbilityAmount(ability),"Choose permanents to tap for "+source.getName());
            }
            if(cost instanceof forge.game.cost.CostPutCounter c && cost.payCostFromSource())return forge.game.cost.PaymentDecision.card(source);
            if(cost instanceof forge.game.cost.CostRemoveCounter c && cost.payCostFromSource()){
                int n=cost.getAmount().equals("All")?source.getCounters(c.counter):cost.getAbilityAmount(ability);
                if(c.counter==null)throw new UnsupportedOperationException("Cost requires selecting counter types");
                // CostRemoveCounter consumes the unowned (Optional.empty) row,
                // as the original human generateCounterTable does. A player
                // row is reserved for added counters and would remove nothing.
                var table=new GameEntityCounterTable();table.put(null,source,c.counter,n);
                return forge.game.cost.PaymentDecision.counters(table);
            }
            if(cost instanceof forge.game.cost.CostMill || cost instanceof forge.game.cost.CostDraw || cost instanceof forge.game.cost.CostGainLife || cost instanceof forge.game.cost.CostDamage)return forge.game.cost.PaymentDecision.number(cost.getAbilityAmount(ability));
            throw new UnsupportedOperationException("Human payment adapter not yet implemented for "+cost.getClass().getSimpleName()+" on "+source.getName());
        }
                @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostBehold cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostBeholdExile cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostGainControl cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostChooseColor cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostChooseCreatureType cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostCollectEvidence cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostDiscard cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostDamage cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostDraw cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostExile cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostExileFromStack cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostExiledMoveToGrave cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostExert cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostEnlist cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostFlipCoin cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostForage cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostRollDice cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostRemoveStoredRoll cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostMill cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostAddMana cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPayLife cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPayEnergy cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostGainLife cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPartMana cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPromiseGift cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPutCardToLib cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostTap cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostSacrifice cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostReturn cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostReveal cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostRevealChosen cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostRemoveAnyCounter cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostRemoveCounter cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPutCounter cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPutCounterYou cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostUntapType cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostUntap cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostUnattach cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostTapType cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostPayShards cost){return decide(cost);}
        @Override public forge.game.cost.PaymentDecision visit(forge.game.cost.CostBlight cost){return decide(cost);}
    }

    static boolean automaticGraveyardOrder(ZoneType destination,SpellAbility cause,Player chooser){
        // Forge's human OWN_CARDS ordering policy: only ask when its rules
        // engine detects an order-sensitive card, or the effect is ReorderZone.
        return destination==ZoneType.Graveyard && (cause==null || cause.getApi()!=forge.game.ability.ApiType.ReorderZone) && !game.isGraveyardOrdered(chooser);
    }
    static boolean automaticExileOrder(CardCollectionView cards,ZoneType destination,SpellAbility cause){
        // Face-up exile has no destination order. Preserve explicit reorder and
        // face-down pile choices, whose ordering can carry rules information.
        return destination==ZoneType.Exile && (cause==null || cause.getApi()!=forge.game.ability.ApiType.ReorderZone)
            && (cause==null || !cause.hasParam("ExileFaceDown")) && cards.stream().noneMatch(Card::isFaceDown);
    }
    static class PassiveController extends PlayerControllerAi {
        private Boolean bufferedKeep;
        private final boolean humanSeat;
        PassiveController(Game g,Player p,LobbyPlayer l){super(g,p,l);humanSeat=l instanceof LocalSeat seat && seat.humanSeat;}
        // PlayerView caches this when the first controller is installed, before
        // the global local reference exists. Bind identity to the registered
        // seat, never to a display name or the previous warm-research game.
        @Override public boolean isAI(){return !humanSeat;}
        @Override public CardCollectionView cheatShuffle(CardCollectionView cards){return humanSeat?cards:super.cheatShuffle(cards);}
        @Override public forge.game.cost.CostDecisionMakerBase getCostDecisionMaker(Player p,SpellAbility ability,boolean effect,String prompt){
            return fullHumanChoices && p==local?new HumanPayments(p,ability,effect):super.getCostDecisionMaker(p,ability,effect,prompt);
        }
        @Override public SpellAbility getAbilityToPlay(Card card,List<SpellAbility> offered,forge.util.ITriggerEvent event){
            if(!fullHumanChoices || getPlayer()!=local)return super.getAbilityToPlay(card,offered,event);
            if(offered.isEmpty())return null;if(offered.size()==1)return offered.get(0);
            return optionChoice("Choose how to play "+card.getName(),offered,1,1,Object::toString,offered.get(0)).get(0);
        }
        @Override public boolean payManaCost(forge.card.mana.ManaCost mana,forge.game.cost.CostPartMana part,SpellAbility sa,String prompt,forge.game.mana.ManaConversionMatrix conversion,boolean isAbility){
            if(!researchAdmission || getPlayer()!=local)return super.payManaCost(mana,part,sa,prompt,conversion,isAbility);
            if(fullHumanChoices)return forge.game.player.PlaySpellAbility.payManaCost(this,mana,part,sa,local,prompt,conversion,isAbility);
            // Explicit client auto-tap policy. The pinned inherited implementation
            // simply delegates to this Forge utility; no choice is hidden here.
            // Unusual costs or mana sources need a separate audited adapter.
            if(mana.getGenericCost()==0 && !mana.iterator().hasNext()){
                researchCallbackAudit.add("automatic-zero-mana-payment");
                return true;
            }
            boolean simple=sa!=null && sa.getPayCosts()!=null;
            if(simple)for(var item:sa.getPayCosts().getCostParts())if(!(item instanceof forge.game.cost.CostPartMana) && !(item instanceof forge.game.cost.CostTap) && !(item instanceof forge.game.cost.CostSacrifice && item.payCostFromSource()))simple=false;
            boolean basicTap=sa!=null && sa.isManaAbility() && sa.getHostCard().getController()==local && auditedFixedLandMana(sa.getHostCard()) && mana.getCMC()==0;
            for(var shard:mana)if(!Set.of("{W}","{U}","{B}","{R}","{G}","{C}").contains(shard.toString()))simple=false;
            if(simple)for(Card c:local.getCardsIn(ZoneType.Battlefield))if(!c.getManaAbilities().isEmpty() && !auditedFixedLandMana(c))simple=false;
            if(!simple && !basicTap){unsupportedDecision="Automatic payment requires audited fixed costs and basic-land sources; source="+(sa==null?"null":sa.getHostCard().getName())+"; costs="+(sa==null || sa.getPayCosts()==null?"null":sa.getPayCosts().getCostParts().stream().map(v->v.getClass().getName()).toList())+"; shards="+java.util.stream.StreamSupport.stream(mana.spliterator(),false).map(Object::toString).toList();throw new UnsupportedOperationException(unsupportedDecision);}
            researchCallbackAudit.add(basicTap?(Set.of("Plains","Island","Swamp","Mountain","Forest").contains(sa.getHostCard().getName())?"automatic-basic-land-tap":"automatic-bound-fixed-land-tap"):"automatic-fixed-mana-and-forced-source-costs");
            return ComputerUtilMana.payManaCost(new forge.game.cost.Cost(mana,isAbility),local,sa,isAbility);
        }
        @Override public boolean confirmAction(SpellAbility sa,PlayerActionConfirmMode mode,String message,List<String> options,Card host,Map<String,Object> params){
            Card card=sa==null?host:sa.getHostCard();
            if(commanderGame() && getPlayer()==local && mode==PlayerActionConfirmMode.ChangeZoneToAltDestination && card!=null && card.isRealCommander() && card.getOwner()==local){
                return chooseCommanderReturn(card,card.getZone().getZoneType());
            }
            if(commanderGame() && getPlayer()==local){unsupportedDecision="Unmapped human Brawl confirmation: "+mode+" / "+message;throw new UnsupportedOperationException(unsupportedDecision);}
            if(researchAdmission && getPlayer()==local){unsupportedDecision="Unmapped human confirmation: "+mode+" / "+message;throw new UnsupportedOperationException(unsupportedDecision);}
            return super.confirmAction(sa,mode,message,options,host,params);
        }
        @Override public boolean confirmReplacementEffect(forge.game.replacement.ReplacementEffect effect,SpellAbility sa,GameEntity affected,String question){
            if(commanderGame() && getPlayer()==local && affected instanceof Card card && card.isRealCommander() && card.getOwner()==local){
                Object original=sa==null?null:sa.getReplacingObject(forge.game.ability.AbilityKey.OriginalParams);
                Object destination=original instanceof Map<?,?> params?params.get(forge.game.ability.AbilityKey.Destination):null;
                if(sa!=null && "Command".equals(sa.getParam("Destination")) && "ReplacedCard".equals(sa.getParam("Defined")) && (destination==ZoneType.Hand || destination==ZoneType.Library))return chooseCommanderReturn(card,(ZoneType)destination);
                unsupportedDecision="Unmapped human commander replacement: "+question;throw new UnsupportedOperationException(unsupportedDecision);
            }
            if(fullHumanChoices && getPlayer()==local)return booleanChoice(sa,question,"replacement-choice");
            if(researchAdmission && getPlayer()==local){unsupportedDecision="Unmapped human replacement choice: "+question;throw new UnsupportedOperationException(unsupportedDecision);}
            return super.confirmReplacementEffect(effect,sa,affected,question);
        }
        private boolean chooseCommanderReturn(Card card,ZoneType alternative){
            boolean[] move={false};commanderDecisionId=card.getId();commanderDecisionZone=alternative.name();JsonArray choices=new JsonArray();
            for(boolean yes:new boolean[]{true,false}){JsonObject choice=new JsonObject();choice.addProperty("returnToCommand",yes);choices.add(choice);}
            waitForDecision("commander_return",choices,values->{
                if(values.size()!=1 || !values.get(0).isJsonObject() || !values.get(0).getAsJsonObject().has("returnToCommand") || !values.get(0).getAsJsonObject().get("returnToCommand").isJsonPrimitive() || !values.get(0).getAsJsonObject().getAsJsonPrimitive("returnToCommand").isBoolean())throw new IllegalArgumentException("Choose whether to return this commander");
                move[0]=values.get(0).getAsJsonObject().get("returnToCommand").getAsBoolean();
            });return move[0];
        }
        @Override public <T extends GameEntity> T chooseSingleEntityForEffect(forge.util.collect.FCollectionView<T> entities,DelayedReveal reveal,SpellAbility sa,String title,boolean optional,Player related,Map<String,Object> params){
            if(getPlayer()!=local)return super.chooseSingleEntityForEffect(entities,reveal,sa,title,optional,related,params);
            if(sa!=null && sa.getApi()==forge.game.ability.ApiType.InternalLegendaryRule){
                Map<Integer,T> offered=new LinkedHashMap<>();JsonArray options=new JsonArray();List<T> selected=new ArrayList<>();
                for(T entity:entities){if(!(entity instanceof Card c) || !ADMITTED_CARDS.contains(c.getName()) || c.getController()!=local || !c.isInZone(ZoneType.Battlefield))throw new UnsupportedOperationException("Legend choice contains an unmapped permanent");offered.put(c.getId(),entity);JsonObject o=new JsonObject();o.addProperty("forgeId",c.getId());options.add(o);}
                waitForDecision("legend_rule",options,values->{if(values.size()!=1)throw new IllegalArgumentException("Choose one legendary permanent to keep");int id=values.get(0).getAsJsonObject().get("forgeId").getAsInt();T choice=offered.get(id);if(choice==null || !((Card)choice).isInZone(ZoneType.Battlefield))throw new IllegalArgumentException("Legendary permanent was not offered");selected.clear();selected.add(choice);});return selected.get(0);
            }
            if(!optional && entities.size()==1)return entities.getFirst();
            unsupportedDecision="Unmapped human single-entity choice: "+title;throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public List<SpellAbility> chooseSpellAbilityToPlay(){
            refreshPodAttackRules();
            if(commanderPod && local!=null && local.hasLost())waitForPodExit();
            if(horde!=null){if(getPlayer()==opponent)return horde.choose();if(horde.victory())return null;}
            if(getPlayer()==local && normalGame())return waitForPriority();
            if(getPlayer()!=local && fullHumanChoices && scenario.equals("card-family") && !researchOpponentSpellPlan.isEmpty()){
                for(Card card:getPlayer().getCardsIn(ZoneType.Hand))if(card.getName().equals(researchOpponentSpellPlan.peekFirst()))for(SpellAbility a:card.getAllPossibleAbilities(getPlayer(),false))if(a.isSpell() && !a.usesTargeting()){
                    a.setActivatingPlayer(getPlayer());if(a.canPlay() && ComputerUtilCost.canPayCost(a,getPlayer(),false)){researchOpponentSpellPlan.removeFirst();return List.of(a);}
                }
            }
            return aiDuel() && getPlayer()!=local?super.chooseSpellAbilityToPlay():null;
        }
        @Override public boolean playChosenSpellAbility(SpellAbility chosen){
            if(horde!=null && getPlayer()==opponent)return horde.cast(this,chosen);
            if(getPlayer()!=local || !normalGame())return super.playChosenSpellAbility(chosen);
            if(fullHumanChoices){
                targetCancelled=false;humanPaymentCancelled=false;unpaidHandSpellX=null;
                if(chosen.isSpell())chosen=chooseHumanCastAbility(chosen.getHostCard());
                else if(chosen.isLandAbility())chosen=chooseHumanLandAbility(chosen.getHostCard());
                boolean played=chosen!=null && (chosen.isLandAbility()?playHumanLand(chosen):playHumanDeclaration(chosen));
                // Canceling the offered prepayment targets is a successful UI
                // action. Forge correctly returns false for the unplayed ability;
                // do not turn that explicit cancellation into a rejected command.
                boolean canceled=targetCancelled || humanPaymentCancelled;
                if(!played && !canceled)failedPlays.put(currentRequest.get("id").getAsString(),castRejection("Human play could not complete its original Forge costs"));
                return played;
            }
            boolean played;
            if(chosen.isLandAbility()){played=chosen.canPlay();if(played)chosen.resolve();}
            else if(chosen.isManaAbility())played=ComputerUtil.playNoStack(local,chosen,game,false);
            else {
                if(!selectHumanTargets(chosen))return false;
                played=ComputerUtil.playStack(chosen,local,game);
            }
            if(!played)failedPlays.put(currentRequest.get("id").getAsString(),"Forge could not execute the selected ability");
            return played;
        }
        @Override public Player chooseStartingPlayer(boolean firstGame){
            if(zombieHorde){startingSeat=1;startingPlayerPolicy="local-first";return local;}
            if(!normalGame())return super.chooseStartingPlayer(firstGame);
            if(startingPlayerPolicy.equals("local-first")){startingSeat=1;return multiplayer?playerAtSeat(1):local;}
            if(getPlayer()!=local){Player chosen=super.chooseStartingPlayer(firstGame);startingSeat=seat(chosen);return chosen;}
            JsonArray options=new JsonArray();for(int seat=1;seat<=seatPlayers.size();seat++){JsonObject o=new JsonObject();o.addProperty("startingSeat",seat);options.add(o);}
            waitForDecision("starting_player",options,values->{
                if(values.size()!=1)throw new IllegalArgumentException("Choose exactly one starting seat");
                int seat=values.get(0).getAsJsonObject().get("startingSeat").getAsInt();if(seat<1 || seat>seatPlayers.size())throw new IllegalArgumentException("Starting seat was not offered");startingSeat=seat;
            });
            // Concession may end the decision without selecting a seat. The
            // original GameAction checks game-over immediately after this
            // callback, before opening hands; return a real roster object.
            return game.isGameOver()?getPlayer():playerAtSeat(startingSeat);
        }
        @Override public boolean mulliganKeepHand(Player first,int cardsToReturn){
            if(zombieHorde && getPlayer()==opponent){opponentKept=true;seatKept.put(2,true);return true;}
            if(getPlayer()!=local){boolean keep=super.mulliganKeepHand(first,cardsToReturn);int id=seat(getPlayer());seatKept.put(id,keep);if(!keep)seatMulligans.merge(id,1,Integer::sum);if(getPlayer()==opponent){opponentKept=keep;opponentMulligans=seatMulligans.getOrDefault(id,0);}return keep;}
            if(bufferedKeep!=null){boolean keep=bufferedKeep;bufferedKeep=null;return keep;}
            return askMulligan(cardsToReturn);
        }
        private boolean askMulligan(int cardsToReturn){
            boolean[] keep={true};discardCount=cardsToReturn;
            JsonArray options=new JsonArray();for(boolean accept:new boolean[]{true,false}){JsonObject o=new JsonObject();o.addProperty("keep",accept);options.add(o);}
            waitForDecision("mulligan",options,values->{
                if(values.size()!=1 || !values.get(0).getAsJsonObject().has("keep"))throw new IllegalArgumentException("Choose keep or mulligan");
                boolean accepted=values.get(0).getAsJsonObject().get("keep").getAsBoolean();
                if(!accepted && cardsToReturn>=local.getStartingHandSize())throw new IllegalArgumentException("Cannot mulligan below zero cards; keep this hand");
                keep[0]=accepted;seatKept.put(inputSeat(),accepted);if(!keep[0])mulligans++;
            });return keep[0];
        }
        @Override public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand,int count){
            if(getPlayer()!=local)return super.tuckCardsViaMulligan(hand,count);
            if(count==0)return new CardCollection();
            // This Forge build tucks before asking Keep. Ask the native London
            // question while all seven are still visible, and buffer its answer
            // for Forge's following callback. A rejected hand will immediately
            // be shuffled again, so its unobservable bottom choice uses the
            // offered first N; a kept hand always requires the player's choice.
            bufferedKeep=askMulligan(count);
            if(game.isGameOver())return new CardCollection();
            if(!bufferedKeep){CardCollection obsolete=new CardCollection();for(Card c:hand){if(obsolete.size()==count)break;obsolete.add(c);}event(Map.of("kind","obsolete-mulligan-bottom","count",count,"policy","first offered cards; rejected hand immediately reshuffled by Forge"));return obsolete;}
            discardCount=count;JsonArray options=new JsonArray();CardCollection chosen=new CardCollection();
            for(Card c:hand){JsonObject o=new JsonObject();o.addProperty("forgeId",c.getId());options.add(o);}
            waitForDecision("mulligan_bottom",options,values->{
                if(values.size()!=count)throw new IllegalArgumentException("Forge requires exactly "+count+" cards to bottom");
                chosen.clear();Set<Integer> unique=new HashSet<>();
                for(JsonElement v:values){int id=v.getAsJsonObject().get("forgeId").getAsInt();if(!unique.add(id))throw new IllegalArgumentException("duplicate bottom card");Card c=findCard(id);if(!hand.contains(c))throw new IllegalArgumentException("bottom card was not in the offered hand");chosen.add(c);}
            });return chosen;
        }
        @Override public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int count){
            if(getPlayer()!=local)return super.chooseCardsToDiscardToMaximumHandSize(count);
            discardCount=count;JsonArray options=new JsonArray();CardCollection selected=new CardCollection();
            for(Card c:local.getCardsIn(ZoneType.Hand)){JsonObject option=new JsonObject();option.addProperty("forgeId",c.getId());options.add(option);}
            waitForDecision("discard",options,assignments->{
                if(assignments.size()!=count)throw new IllegalArgumentException("Forge requires exactly "+count+" discards");
                selected.clear();Set<Integer> unique=new HashSet<>();
                for(JsonElement e:assignments){int id=e.getAsJsonObject().get("forgeId").getAsInt();if(!unique.add(id))throw new IllegalArgumentException("duplicate discard");Card c=findCard(id);if(c.getController()!=local || !c.isInZone(ZoneType.Hand))throw new IllegalArgumentException("discard must be in local hand");selected.add(c);}
            });return selected;
        }
        @Override public CardCollectionView orderMoveToZoneList(CardCollectionView cards,ZoneType destination,SpellAbility cause){
            if(getPlayer()!=local)return super.orderMoveToZoneList(cards,destination,cause);
            if(fullHumanChoices && automaticGraveyardOrder(destination,cause,getPlayer()))return new CardCollection(cards);
            if(fullHumanChoices && destination==ZoneType.Graveyard){
                for(Card c:cards)if(!MAPPED_OBJECTS.contains(presentationKey(c)))throw new UnsupportedOperationException("Unmapped graveyard ordering identity: "+presentationKey(c));
                CardCollection ordered=new CardCollection();
                if(cards.size()<2){ordered.addAll(cards);return ordered;}
                List<Card> offered=new ArrayList<>();for(Card c:cards)offered.add(c);
                JsonObject context=choiceSource(cause);context.addProperty("destination","Graveyard");
                ordered.addAll(selectChoice("order","Order cards entering the graveyard",offered,offered.size(),offered.size(),false,c->{JsonObject o=new JsonObject();o.addProperty("forgeId",c.getId());o.addProperty("entityKind","card");o.addProperty("label",c.getName());o.addProperty("privateToSeat",inputSeat());o.addProperty("identityVisible",true);return o;},context));
                return ordered;
            }
            if(destination!=ZoneType.Graveyard){
                if(!researchAdmission)return super.orderMoveToZoneList(cards,destination,cause);
                unsupportedDecision="Unmapped human zone ordering: "+destination;throw new UnsupportedOperationException(unsupportedDecision);
            }
            Map<Integer,Card> offered=new LinkedHashMap<>();JsonArray options=new JsonArray();
            for(Card c:cards){
                if(c.getOwner()!=local || !MAPPED_OBJECTS.contains(c.getName()) || c.isInZone(ZoneType.Library)){
                    unsupportedDecision="Graveyard ordering needs mapped public/local-hand objects";throw new UnsupportedOperationException(unsupportedDecision);
                }
                offered.put(c.getId(),c);JsonObject option=new JsonObject();option.addProperty("forgeId",c.getId());options.add(option);
            }
            if(cards.size()<2){CardCollection forced=new CardCollection();forced.addAll(cards);return forced;}
            orderDecisionZone=destination.name();CardCollection chosen=new CardCollection();
            waitForDecision("order_cards",options,values->{
                if(values.size()!=offered.size())throw new IllegalArgumentException("Order every offered card exactly once");
                CardCollection selection=new CardCollection();Set<Integer> unique=new HashSet<>();
                for(JsonElement value:values){JsonElement raw=value.getAsJsonObject().get("forgeId");
                    if(raw==null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isNumber() || !raw.getAsString().matches("[0-9]+"))throw new IllegalArgumentException("Ordering needs integer original object IDs");
                    int id=raw.getAsInt();Card c=offered.get(id);if(c==null || !unique.add(id))throw new IllegalArgumentException("Duplicate or unoffered ordered card");selection.add(c);
                }
                chosen.clear();chosen.addAll(selection);
            });return chosen;
        }
        @Override public void declareAttackers(Player p,Combat combat){
            if(horde!=null && p==opponent){for(Card c:p.getCreaturesInPlay())if(CombatUtil.canAttack(c,local))combat.addAttacker(c,local);return;}
            if(p!=local){
                if(aiDuel()){
                    refreshPodAttackRules();super.declareAttackers(p,combat);
                    if(tenPlayerPod)for(Card attacker:combat.getAttackers())event(Map.of("kind","pod-attack-declared","sourceForgeId",attacker.getId(),"attackingSeat",seat(p),"targetSeat",seat(combat.getDefendingPlayerRelatedTo(attacker)),"nearestLeft",seat(game.getNextPlayerAfter(p,forge.game.Direction.Left)),"livingPlayers",podAliveCount));
                    return;
                }
                if(scenario.startsWith("defend") || researchOpponentAttackAll)for(Card c:p.getCreaturesInPlay())if(CombatUtil.canAttack(c,local))combat.addAttacker(c,local);
                return;
            }
            JsonArray options=new JsonArray();
            for(Card c:p.getCreaturesInPlay()){
                JsonArray recipients=new JsonArray();
                for(Player defending:p.getOpponents()){
                    if(CombatUtil.canAttack(c,defending)){JsonObject r=new JsonObject();r.addProperty("targetSeat",seat(defending));r.addProperty("targetForgeId",0);recipients.add(r);}
                    for(Card pw:defending.getCardsIn(ZoneType.Battlefield))if(pw.isPlaneswalker() && CombatUtil.canAttack(c,pw)){
                        JsonObject r=new JsonObject();r.addProperty("targetSeat",seat(defending));r.addProperty("targetForgeId",pw.getId());recipients.add(r);
                    }
                }
                // A battle's protector, not its controller, defends it. A local
                // player's Siege is therefore a legal attack destination too.
                for(Card battle:game.getCardsIn(ZoneType.Battlefield))if(battle.isBattle() && battle.getProtectingPlayer()!=null && p.getOpponents().contains(battle.getProtectingPlayer()) && CombatUtil.canAttack(c,battle)){
                    JsonObject r=new JsonObject();r.addProperty("targetSeat",seat(battle.getProtectingPlayer()));r.addProperty("targetForgeId",battle.getId());recipients.add(r);
                }
                if(recipients.size()>0){JsonObject option=new JsonObject();option.addProperty("forgeId",c.getId());option.addProperty("targetSeat",recipients.get(0).getAsJsonObject().get("targetSeat").getAsInt());option.add("attackTargets",recipients);options.add(option);}
            }
            waitForDecision("attackers",options,assignments->{
                combat.clearAttackers();
                for(JsonElement e:assignments){JsonObject a=e.getAsJsonObject();if(a.get("targetSeat").getAsInt()!=0){int target=a.has("targetForgeId")?a.get("targetForgeId").getAsInt():0;combat.addAttacker(findCard(a.get("forgeId").getAsInt()),target==0?playerAtSeat(a.get("targetSeat").getAsInt()):findCard(target));}}
                if(!CombatUtil.validateAttackers(combat)){combat.clearAttackers();throw new IllegalArgumentException("Forge rejected the complete attacker declaration");}
            });
        }
        @Override public void declareBlockers(Player p,Combat combat){
            if(horde!=null && p==opponent)return;
            if(p!=local){
                if(aiDuel()){super.declareBlockers(p,combat);return;}
                if(scenario.contains("blocked") || researchOpponentBlockAll)for(Card c:p.getCreaturesInPlay())for(Card a:combat.getAttackers())if(CombatUtil.canBlock(a,c,combat)){combat.addBlocker(a,c);break;}
                if(researchOpponentBlockAll){String error=CombatUtil.validateBlocks(combat,p);if(error!=null)throw new IllegalArgumentException("Authored block-all opponent is illegal: "+error);}
                return;
            }
            JsonArray options=new JsonArray();
            for(Card c:p.getCreaturesInPlay()){
                JsonArray attackers=new JsonArray();for(Card a:combat.getAttackers())if(CombatUtil.canBlock(a,c,combat))attackers.add(a.getId());
                if(attackers.size()>0){JsonObject option=new JsonObject();option.addProperty("forgeId",c.getId());option.add("attackerIds",attackers);options.add(option);}
            }
            waitForDecision("blockers",options,assignments->{
                for(Card c:p.getCreaturesInPlay())combat.undoBlockingAssignment(c);
                for(JsonElement e:assignments){JsonObject a=e.getAsJsonObject();for(JsonElement id:a.getAsJsonArray("attackerIds"))combat.addBlocker(findCard(id.getAsInt()),findCard(a.get("forgeId").getAsInt()));}
                String error=CombatUtil.validateBlocks(combat,p);if(error!=null){for(Card c:p.getCreaturesInPlay())combat.undoBlockingAssignment(c);throw new IllegalArgumentException(error);}
            });
        }
        @Override public Map<Card,Integer> assignCombatDamage(Card source,CardCollectionView recipients,CardCollectionView remaining,int total,GameEntity defender,boolean overrideOrder){
            if(getPlayer()!=local)return super.assignCombatDamage(source,recipients,remaining,total,defender,overrideOrder);
            if(source.hasKeyword("Banding")){
                unsupportedDecision="Unmapped keyword combat damage allocation";throw new UnsupportedOperationException(unsupportedDecision);
            }
            boolean trample=source.hasKeyword(forge.game.keyword.Keyword.TRAMPLE) && !recipients.isEmpty() && game.getCombat()!=null && game.getCombat().isAttacking(source);
            if(trample){
                // Forge may substitute the player for Trample:Planeswalker;
                // the callback argument, not the original attack target, owns spillover.
                if(!(defender instanceof Player) && !(defender instanceof Card) || defender==local){unsupportedDecision="Trample allocation requires an actual defender";throw new UnsupportedOperationException(unsupportedDecision);}
            }
            if(!trample && recipients.size()<=1){Map<Card,Integer> forced=new LinkedHashMap<>();forced.put(recipients.isEmpty()?null:recipients.get(0),total);return forced;}
            if(!overrideOrder && recipients.size()>1){unsupportedDecision="Unmapped ordered combat damage choice";throw new UnsupportedOperationException(unsupportedDecision);}
            damageSourceId=source.getId();damageTotal=total;damagePolicy="combat";
            JsonArray options=new JsonArray();Map<Integer,Card> offered=new LinkedHashMap<>();Map<Card,Integer> lethal=new LinkedHashMap<>();int unassigned=total;
            // Recovered native priority: lethal in displayed order, then the
            // remainder to the last recipient. This only suggests UI values;
            // the rules wait for an explicit complete human submission.
            for(Card card:recipients){
                int needed=card.getExcessDamageValue(source.hasKeyword(forge.game.keyword.Keyword.DEATHTOUCH));lethal.put(card,needed);
                int suggestion=Math.min(unassigned,needed);unassigned-=suggestion;
                offered.put(card.getId(),card);JsonObject option=new JsonObject();option.addProperty("forgeId",card.getId());option.addProperty("lethalDamage",needed);option.addProperty("assignedDamage",suggestion);options.add(option);
            }
            if(trample){
                JsonObject option=new JsonObject();int defenderId;
                if(defender instanceof Player player){int defendingSeat=seat(player);defenderId=-1000000-defendingSeat;option.addProperty("targetKind","player");option.addProperty("targetSeat",defendingSeat);}
                else {defenderId=((Card)defender).getId();option.addProperty("targetKind","card");}
                if(offered.containsKey(defenderId))throw new UnsupportedOperationException("Defender also occurs among damage recipients");
                offered.put(defenderId,null);option.addProperty("forgeId",defenderId);option.addProperty("lethalDamage",0);option.addProperty("assignedDamage",unassigned);options.add(option);
            }else if(unassigned>0){JsonObject last=options.get(options.size()-1).getAsJsonObject();last.addProperty("assignedDamage",last.get("assignedDamage").getAsInt()+unassigned);}
            Map<Card,Integer> result=new LinkedHashMap<>();
            waitForDecision("assign_damage",options,values->{
                if(values.size()!=offered.size())throw new IllegalArgumentException("Assign damage to every offered recipient, including zero allocations");
                Map<Card,Integer> selected=new LinkedHashMap<>();int sum=0;
                for(JsonElement value:values){JsonObject entry=value.getAsJsonObject();int id=entry.get("forgeId").getAsInt();Card card=offered.get(id);JsonElement amount=entry.get("amount");
                    if(!offered.containsKey(id) || selected.containsKey(card))throw new IllegalArgumentException("Duplicate or unoffered damage recipient");
                    if(amount==null || !amount.isJsonPrimitive() || !amount.getAsJsonPrimitive().isNumber() || !amount.getAsString().matches("[0-9]+"))throw new IllegalArgumentException("Damage must be a nonnegative integer");
                    int count=Integer.parseInt(amount.getAsString());if(count<0 || count>total)throw new IllegalArgumentException("Damage exceeds the source total");sum+=count;selected.put(card,count);
                }
                if(sum!=total)throw new IllegalArgumentException("All combat damage must be assigned exactly once");
                if(trample && selected.getOrDefault(null,0)>0)for(Card card:recipients)if(selected.getOrDefault(card,0)<lethal.get(card))throw new IllegalArgumentException("Assign lethal to every recipient before trample damage to the defender");
                result.clear();result.putAll(selected);
            });return result;
        }
    }
    static int choiceInteger(JsonObject value,String field){
        JsonElement raw=value.get(field);
        if(raw==null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isNumber() || !raw.getAsString().matches("-?(0|[1-9][0-9]*)"))throw new IllegalArgumentException("Choice needs integer "+field);
        try{return Integer.parseInt(raw.getAsString());}catch(NumberFormatException ex){throw new IllegalArgumentException("Choice integer is outside supported range");}
    }
    static void choiceFields(JsonObject value,String... fields){
        if(!value.keySet().equals(new HashSet<>(Arrays.asList(fields))))throw new IllegalArgumentException("Unexpected choice fields");
    }
    static void sharedDecision(JsonObject spec,Consumer<JsonArray> submit){
        if(!researchAdmission || !(local.getController() instanceof ResearchStrictController))throw new UnsupportedOperationException("Shared choices await native acceptance; independent research runtime required");
        if(sharedChoice!=null)throw new IllegalStateException("Nested shared choice has not completed");
        spec.addProperty("schema",1);sharedChoice=spec;
        try{waitForDecision("choice",spec.getAsJsonArray("options"),submit);}finally{sharedChoice=null;}
    }
    static JsonObject choiceSpec(String type,String prompt){
        JsonObject value=new JsonObject();value.addProperty("type",type);value.addProperty("prompt",prompt==null?"Choose":prompt);value.add("options",new JsonArray());return value;
    }
    static JsonObject choiceSource(SpellAbility source){
        JsonObject value=new JsonObject();
        if(source!=null){
            Card host=source.getHostCard();int sourceId=keywordPresentationSource(host);
            if(sourceId==0)throw new UnsupportedOperationException("Unmapped choice effect source");
            value.addProperty("sourceForgeId",sourceId);
            boolean registered=false;for(Card c:game.getCardsInGame())if(c.getId()==host.getId()){registered=true;break;}
            if(fullHumanChoices && (host.getZone()==null || source.isCopied() && !registered))value.add("pendingCopyObject",JSON.toJsonTree(card(host,host.getZone()==null?"Limbo":null)));
        }
        return value;
    }
    static <T> List<T> selectChoice(String type,String prompt,List<T> offered,int minimum,int maximum,boolean repeats,java.util.function.Function<T,JsonObject> describe){
        return selectChoice(type,prompt,offered,minimum,maximum,repeats,describe,new JsonObject());
    }
    static <T> List<T> selectChoice(String type,String prompt,List<T> offered,int minimum,int maximum,boolean repeats,java.util.function.Function<T,JsonObject> describe,JsonObject context){
        int optionLimit=fullHumanChoices && type.equals("card-name")?32768:1024;
        if(minimum<0 || maximum<minimum || maximum>1024 || offered.size()>optionLimit || (!repeats && minimum>offered.size()))throw new UnsupportedOperationException("Invalid or unbounded shared selection");
        if(maximum==0)return new ArrayList<>();
        // No decision exists when Forge offers exactly one required object.
        // Optional selections and multi-object permutations still prompt.
        // Keep explicit look/reveal acknowledgement for private information.
        if(minimum==1 && maximum==1 && offered.size()==1 && !type.equals("look")){
            researchCallbackAudit.add("forced-single-choice:"+type);
            return new ArrayList<>(offered);
        }
        JsonObject spec=choiceSpec(type,prompt);for(var field:context.entrySet())spec.add(field.getKey(),field.getValue());spec.addProperty("min",minimum);spec.addProperty("max",repeats?maximum:Math.min(maximum,offered.size()));spec.addProperty("repeats",repeats);
        for(int i=0;i<offered.size();i++){JsonObject option=describe.apply(offered.get(i));option.addProperty("choiceId",i+1);spec.getAsJsonArray("options").add(option);}
        List<T> result=new ArrayList<>();
        sharedDecision(spec,values->{
            if(values==null || values.size()<minimum || values.size()>spec.get("max").getAsInt())throw new IllegalArgumentException("Selection count is outside Forge bounds");
            Set<Integer> seen=new HashSet<>();List<T> selected=new ArrayList<>();
            for(JsonElement element:values){JsonObject value=element.getAsJsonObject();choiceFields(value,"choiceId");int id=choiceInteger(value,"choiceId");if(id<1 || id>offered.size() || (!repeats && !seen.add(id)))throw new IllegalArgumentException("Choice was repeated or not offered");selected.add(offered.get(id-1));}
            result.clear();result.addAll(selected);
        });return result;
    }
    static org.apache.commons.lang3.tuple.ImmutablePair<CardCollection,CardCollection> partitionChoice(CardCollection cards,String other){
        CardCollection top=new CardCollection(),rest=new CardCollection();if(cards.isEmpty())return org.apache.commons.lang3.tuple.ImmutablePair.of(top,rest);
        JsonObject spec=choiceSpec("partition",other.equals("bottom")?"Scry: order cards on top or bottom":"Surveil: order cards on top or move to graveyard");
        int source=resolvingSource();if(source!=0)spec.addProperty("sourceForgeId",source);
        spec.addProperty("count",cards.size());spec.addProperty("topOrder","next card drawn first");spec.addProperty("otherOrder",other.equals("bottom")?"closest to library top first":"Forge insertion order");
        spec.add("groups",JSON.toJsonTree(List.of("top",other)));
        Map<Integer,Card> identities=new LinkedHashMap<>();
        for(Card card:cards){if(identities.put(card.getId(),card)!=null)throw new IllegalStateException("Duplicate offered card identity");JsonObject option=new JsonObject();option.addProperty("choiceId",card.getId());option.addProperty("forgeId",card.getId());option.addProperty("label",card.getName());option.addProperty("privateToSeat",inputSeat());spec.getAsJsonArray("options").add(option);}
        sharedDecision(spec,values->{
            if(values==null || values.size()!=identities.size())throw new IllegalArgumentException("Partition must contain every offered card once");
            Set<Integer> seen=new HashSet<>();CardCollection selectedTop=new CardCollection(),selectedRest=new CardCollection();
            for(JsonElement element:values){JsonObject value=element.getAsJsonObject();choiceFields(value,"choiceId","group");int id=choiceInteger(value,"choiceId");JsonElement raw=value.get("group");if(!raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString())throw new IllegalArgumentException("Partition group must be a string");String group=raw.getAsString();Card card=identities.get(id);if(card==null || !seen.add(id) || !(group.equals("top") || group.equals(other)))throw new IllegalArgumentException("Invalid, repeated or unoffered partition entry");if(group.equals("top"))selectedTop.add(card);else selectedRest.add(card);}
            top.clear();top.addAll(selectedTop);rest.clear();rest.addAll(selectedRest);
        });return org.apache.commons.lang3.tuple.ImmutablePair.of(top,rest);
    }
    static String cardNameChoice(SpellAbility source,List<forge.card.ICardFace> faces,String prompt){
        List<forge.card.ICardFace> offered=new ArrayList<>();Set<Integer> seen=new HashSet<>();
        for(var face:faces){Integer id=CARD_NAME_IDS.get(face.getName());if(id!=null && seen.add(id))offered.add(face);}
        if(offered.isEmpty())throw new UnsupportedOperationException("No Arena-present card name satisfies the Forge name restriction");
        return selectChoice("card-name",prompt,offered,1,1,false,face->{JsonObject value=new JsonObject();value.addProperty("label",face.getName());value.addProperty("nativeTitleId",CARD_NAME_IDS.get(face.getName()));return value;},choiceSource(source)).get(0).getName();
    }
    static int numberChoice(SpellAbility source,String prompt,int minimum,int maximum){
        return numberChoice(source,prompt,minimum,maximum,null);
    }
    static Integer numberChoice(SpellAbility source,String prompt,int minimum,int maximum,String context){
        if(maximum<minimum)throw new IllegalArgumentException("Invalid numeric choice bounds");
        if(minimum==maximum){researchCallbackAudit.add("forced-number:"+minimum);return minimum;}
        JsonObject spec=choiceSpec("number",prompt);spec.addProperty("min",minimum);spec.addProperty("max",maximum);Integer[] result={minimum};
        if(context!=null)spec.addProperty("context",context);
        for(var field:choiceSource(source).entrySet())spec.add(field.getKey(),field.getValue());
        boolean canCancel="announce-x".equals(context) && source!=null && source==announcingHandSpell;
        if(canCancel)spec.addProperty("cancelX",true);
        sharedDecision(spec,values->{
            if(values==null || values.size()!=1)throw new IllegalArgumentException("Choose exactly one number");
            JsonObject value=values.get(0).getAsJsonObject();
            if(canCancel && value.has("cancelX") && value.get("cancelX").isJsonPrimitive() &&
               value.getAsJsonPrimitive("cancelX").isBoolean() && value.get("cancelX").getAsBoolean()){
                choiceFields(value,"cancelX");
                // Null is Forge's own decline signal, before setupTargets/payCost.
                humanPaymentCancelled=true;result[0]=null;return;
            }
            choiceFields(value,"number");int number=choiceInteger(value,"number");
            if(number<minimum || number>maximum)throw new IllegalArgumentException("Number is outside Forge bounds");
            result[0]=number;
        });
        return result[0];
    }
    // Forge retains the other applicable replacements during the selected
    // one. Only annotate a unanimous set of simple, unconditional effects.
    static forge.game.ability.ApiType pendingLandOrientation(SpellAbility ability){
        var current=ability.getRootAbility().getReplacementEffect();
        var pending=current==null?null:current.getOtherChoices();
        if(pending==null || pending.isEmpty())return null;
        forge.game.ability.ApiType result=null;
        for(var effect:pending){
            if(effect.hasRun() || effect.isSuppressed() || effect.getMode()!=forge.game.replacement.ReplacementType.Moved
                || !"Battlefield".equals(effect.getParam("Destination")) || !"Updated".equals(effect.getParam("ReplacementResult"))
                || !Set.of("Event","ValidCard","Destination","ReplaceWith","ReplacementResult","ActiveZones","Description").containsAll(effect.getMapParams().keySet()))return null;
            SpellAbility change=effect.getOverridingAbility();
            if(change==null || change.getSubAbility()!=null || !"True".equals(change.getParam("ETB"))
                || !"ReplacedCard".equals(change.getParam("Defined")) || !Set.of("DB","ETB","Defined").containsAll(change.getMapParams().keySet()))return null;
            var api=change.getApi();
            if(api!=forge.game.ability.ApiType.Tap && api!=forge.game.ability.ApiType.Untap || result!=null && result!=api)return null;
            result=api;
        }
        return result;
    }
    // Printed offers describe what the selected source can add before any
    // replacement effects. Actual mana in the pool is still read from Forge.
    static int printedManaMask(SpellAbility ability,boolean choices){
        if(ability.getApi()!=forge.game.ability.ApiType.Mana || ability.getSubAbility()!=null
            || ability.hasParam("RestrictValid") || ability.hasParam("Amount") && !"1".equals(ability.getParam("Amount")))return 0;
        String produced=ability.getParam("Produced");
        if(produced==null)return 0;
        if(produced.length()==1)return forge.card.mana.ManaAtom.fromName(produced.charAt(0));
        if(!choices)return 0;
        if("Any".equals(produced))return forge.card.mana.ManaAtom.ALL_MANA_COLORS;
        if(!produced.startsWith("Combo "))return 0;
        int mask=0;
        for(String symbol:produced.substring(6).split(" ")){
            if(symbol.length()!=1 || "WUBRGC".indexOf(symbol)<0)return 0;
            mask|=forge.card.mana.ManaAtom.fromName(symbol.charAt(0));
        }
        return mask;
    }
    private static final Set<String> SIMPLE_MANA_PARAMS=Set.of("AB","Produced","Amount","Secondary","Cost","SpellDescription");
    static int fixedLandOffer(SpellAbility ability){
        if(!ability.getHostCard().isLand() || !"T".equals(ability.getParam("Cost"))
            || !SIMPLE_MANA_PARAMS.containsAll(ability.getMapParams().keySet())
            || ability.getPayCosts()==null || !ability.getPayCosts().hasTapCost() || ability.getPayCosts().getCostParts().size()!=1)return 0;
        return printedManaMask(ability,false);
    }
    // Inform the browser about printed costs without advertising a life payment
    // as a free, batchable mana action. Dynamic amounts still need Forge's prompt.
    static int printedTapLife(SpellAbility ability){
        if(!ability.getHostCard().isLand() || !manaLandPayment(ability)
            || !SIMPLE_MANA_PARAMS.containsAll(ability.getMapParams().keySet()))return 0;
        for(var part:ability.getPayCosts().getCostParts())
            if(part instanceof forge.game.cost.CostPayLife life && life.getAmount()!=null && life.getAmount().matches("[1-9][0-9]{0,8}"))
                return Integer.parseInt(life.getAmount());
        return 0;
    }
    static boolean manaLandPayment(SpellAbility ability){
        if(!ability.isActivatedAbility() || !ability.isManaAbility() || ability.getPayCosts()==null
            || !ability.getPayCosts().hasTapCost() || ability.getPayCosts().getCostParts().size()!=2)return false;
        for(var part:ability.getPayCosts().getCostParts())if(part instanceof forge.game.cost.CostPayLife)return true;
        return false;
    }
    static boolean fetchLifePayment(SpellAbility ability){
        return ability!=null && ability.getHostCard()!=null && ability.getHostCard().isLand() && ability.isActivatedAbility() && ability.getApi()==forge.game.ability.ApiType.ChangeZone
            && "Library".equals(ability.getParam("Origin")) && "Battlefield".equals(ability.getParam("Destination"))
            && ability.getPayCosts()!=null && ability.getPayCosts().hasTapCost() && ability.getPayCosts().getCostParts().size()==3
            && ability.getPayCosts().getCostParts().stream().anyMatch(c->c instanceof forge.game.cost.CostPayLife)
            && ability.getPayCosts().getCostParts().stream().anyMatch(c->c instanceof forge.game.cost.CostSacrifice && c.payCostFromSource());
    }
    // Actual optional costs only. Fetch activation, fetched land entry and
    // mana payments are independent, even when two are presented back to back.
    static void describeLandPayment(JsonObject spec,SpellAbility ability,int cost){
        if(ability==null || ability.getHostCard()==null)return;
        Card land=ability.getHostCard();
        if(!land.isLand())return;
        boolean entry=ability.getApi()==forge.game.ability.ApiType.Tap && "True".equals(ability.getParam("ETB"))
            && "Self".equals(ability.getParam("Defined")) && "You".equals(ability.getParam("UnlessPayer"))
            && ("PayLife<"+cost+">").equals(ability.getParam("UnlessCost"));
        boolean fetch=fetchLifePayment(ability);
        int manaId=manaLandPayment(ability)?nativeAbility(ability,false):0;
        if(!entry && !fetch && manaId<=0)return;
        Integer group=CARD_GROUP_IDS.get(presentationKey(land));
        if(group==null)return; // Retain the ordinary life choice for an unknown face.
        String name=land.getName();
        spec.addProperty("landName",name);
        spec.addProperty("sourceGrpId",group);
        spec.addProperty("lifeBefore",local.getLife());
        spec.addProperty("lifeAfter",local.getLife()-cost);
        String prompt="Pay "+cost+" life";
        if(entry){
            spec.addProperty("landEntryPayment",true);
            spec.addProperty("landAlreadyTapped",land.isTapped());
            var pending=pendingLandOrientation(ability);
            prompt+=" for "+name+"?";
            if(pending==forge.game.ability.ApiType.Untap){
                spec.addProperty("landOtherUntap",true);
                prompt+=" Another effect can still untap it.";
            }else if(land.isTapped())prompt+=" It is already tapped. Paying will not untap it.";
            else if(pending==forge.game.ability.ApiType.Tap){
                spec.addProperty("landOtherTap",true);
                prompt+=" Another effect can still tap it.";
            }else prompt+=" Otherwise it enters tapped.";
        }else if(fetch){
            spec.addProperty("fetchLandPayment",true);
            prompt+=" and sacrifice "+name+" to search your library?";
        }else{
            spec.addProperty("landManaPayment",true);
            spec.addProperty("sourceAbilityId",manaId);
            int offered=printedManaMask(ability,true);
            if(offered==forge.card.MagicColor.ALL_COLORS && ability.getManaPart()!=null){
                String chosen=ability.getManaPart().getExpressChoice();
                if(chosen!=null && chosen.length()==1 && "WUBRG".indexOf(chosen)>=0)offered=forge.card.mana.ManaAtom.fromName(chosen);
            }
            if(offered>0)spec.addProperty("manaOfferMask",offered);
            prompt+=" to tap "+name+" for mana?";
        }
        spec.addProperty("prompt",prompt);
    }
    // Preview a fixed, single-part trigger cost. Do not convert acceptance
    // into payment: Forge retains control of any payment and its timing.
    static void describeTriggerCost(JsonObject spec,SpellAbility source){
        if(!(source instanceof forge.game.trigger.WrappedAbility trigger))return;
        SpellAbility wrapped=trigger.getWrappedAbility();
        if(wrapped==null || wrapped.getPayCosts()==null)return;
        var parts=wrapped.getPayCosts().getCostParts();
        if(parts.size()!=1 || wrapped.getPayCosts().hasXInAnyCostPart())return;
        var part=parts.get(0);
        if(part instanceof forge.game.cost.CostPartMana mana){
            var cost=mana.getMana();
            if(cost!=null && cost.isPureGeneric() && cost.getGenericCost()>0)spec.addProperty("triggerCostMana",cost.getGenericCost());
        }
        else if(part instanceof forge.game.cost.CostPayLife life && life.getAmount()!=null && life.getAmount().matches("[1-9][0-9]{0,8}"))
            spec.addProperty("triggerCostLife",Integer.parseInt(life.getAmount()));
    }
    static boolean booleanChoice(SpellAbility source,String prompt,String context){
        return booleanChoice(source,prompt,context,null);
    }
    static boolean booleanChoice(SpellAbility source,String prompt,String context,Integer paymentAmount){
        return booleanChoice(source,prompt,context,paymentAmount,0,0,0,0);
    }
    static boolean booleanChoice(SpellAbility source,String prompt,String context,Integer paymentAmount,
                                 int manaMask,int lifeReserved,int symbol,int symbolCount){
        if(scenario.equals("card-family") && fixtureConfig!=null && fixtureConfig.has("traceChoices") && fixtureConfig.get("traceChoices").getAsBoolean())researchEvent(Map.of("kind","choice-callsite","context",context,"prompt",prompt,"callers",StackWalker.getInstance().walk(s->s.limit(10).map(Object::toString).toList())));
        JsonObject spec=choiceSpec("confirm",prompt);spec.addProperty("context",context);boolean[] result={false};
        if(paymentAmount!=null){if(paymentAmount<0 || !Set.of("life-payment","phyrexian-payment","energy-payment").contains(context))throw new IllegalArgumentException("Invalid explicit payment presentation");spec.addProperty(context.equals("energy-payment")?"energyAmount":"lifeAmount",paymentAmount);}
        // The life payment is committed once, after all the symbols are
        // chosen. Include prior choices in the preview without spending them.
        if(fullHumanChoices && symbol>0 && paymentAmount!=null){
            spec.addProperty("manaAlternativeMask",manaMask);
            spec.addProperty("lifeReserved",lifeReserved);
            spec.addProperty("paymentSymbol",symbol);
            spec.addProperty("paymentSymbolCount",symbolCount);
            spec.addProperty("lifeBefore",local.getLife());
            spec.addProperty("lifeAfter",local.getLife()-lifeReserved-paymentAmount);
        }else if(fullHumanChoices && "life-payment".equals(context) && paymentAmount!=null && paymentAmount>0)describeLandPayment(spec,source,paymentAmount);
        if(fullHumanChoices && "optional-trigger".equals(context))describeTriggerCost(spec,source);
        for(var field:choiceSource(source).entrySet())spec.add(field.getKey(),field.getValue());
        sharedDecision(spec,values->{if(values==null || values.size()!=1)throw new IllegalArgumentException("Choose exactly one confirmation");JsonObject value=values.get(0).getAsJsonObject();choiceFields(value,"accept");JsonElement accept=value.get("accept");if(!accept.isJsonPrimitive() || !accept.getAsJsonPrimitive().isBoolean())throw new IllegalArgumentException("Confirmation must be boolean");result[0]=accept.getAsBoolean();});return result[0];
    }
    static class HeadlessChoiceController extends PassiveController {
        private boolean forcedMandatoryTrigger(SpellAbility ability){
            if(!ability.isTrigger() || ability.isCopied() || ability.isOptionalTrigger() || !ability.isMandatory())return false;
            int count=0;for(SpellAbility part=ability;part!=null;part=part.getSubAbility())if(++count>64 || part.isAnnouncing("X") || part.usesTargeting() && (!researchAdmission || nativeAbility(ability,true)==0))return false;
            return true;
        }
        @Override public void orderAndPlaySimultaneousSa(List<SpellAbility> abilities){
            if(getPlayer()!=local){super.orderAndPlaySimultaneousSa(abilities);return;}
            if(abilities.isEmpty())return;
            if(fullHumanChoices){
                List<SpellAbility> remaining=new ArrayList<>(abilities),ordered=new ArrayList<>();
                // Arena's native Auto Order Triggers preference is forwarded
                // with local input. Preserve Forge's stable offered order by
                // default; manual mode keeps the explicit permutation.
                if(autoOrderTriggers && remaining.size()>1)researchCallbackAudit.add("auto-order-triggers:"+remaining.size());
                while(!autoOrderTriggers && remaining.size()>1){
                    SpellAbility next=sourceOrderChoice("Choose the ability that resolves next",remaining,a->a.getHostCard(),Object::toString).get(0);
                    ordered.add(next);remaining.remove(next);
                }
                ordered.addAll(remaining);
                for(int i=ordered.size()-1;i>=0;i--){
                    SpellAbility next=ordered.get(i);
                    if(next.isTrigger() && !next.isCopied()){forge.game.player.PlaySpellAbility.playSpellAbility(this,getPlayer(),next);continue;}
                    if(next.isCopied()){
                        if(next.isSpell()){
                            if(!next.getHostCard().isInZone(ZoneType.Stack))next.setHostCard(game.getAction().moveToStack(next.getHostCard(),next));
                            else game.getStackZone().add(next.getHostCard());
                        }
                        if(next.isMayChooseNewTargets())next.setupNewTargets(getPlayer());
                    }
                    game.getStack().add(next);
                }
                return;
            }
            if(abilities.size()!=1 || !forcedMandatoryTrigger(abilities.get(0))){unsupportedDecision="Unmapped human trigger ordering, optional trigger or triggered target: "+abilities.stream().map(a->a.getHostCard().getName()).toList();throw new UnsupportedOperationException(unsupportedDecision);}
            SpellAbility ability=abilities.get(0);String audit="forced-single-mandatory-trigger:"+ability.getHostCard().getId()+":"+ability.getId();if(!researchCallbackAudit.contains(audit))researchCallbackAudit.add(audit);
            if(!forge.game.player.PlaySpellAbility.playSpellAbility(this,getPlayer(),ability))throw new UnsupportedOperationException("Original human trigger execution refused the mandatory ability");
        }
        @Override public boolean playTrigger(Card host,forge.game.trigger.WrappedAbility ability,boolean mandatory){
            if(getPlayer()!=local)return super.playTrigger(host,ability,mandatory);
            if(fullHumanChoices)return forge.game.player.PlaySpellAbility.playSpellAbilityNoStack(this,getPlayer(),ability,false);
            if(!mandatory || !forcedMandatoryTrigger(ability)){unsupportedDecision="Unmapped optional or targeted no-stack trigger";throw new UnsupportedOperationException(unsupportedDecision);}
            return forge.game.player.PlaySpellAbility.playSpellAbilityNoStack(this,getPlayer(),ability,false);
        }

        @Override public forge.game.staticability.StaticAbility chooseSingleStaticAbility(List<forge.game.staticability.StaticAbility> choices){
            if(getPlayer()!=local)return super.chooseSingleStaticAbility(choices);
            // The pinned Human controller returns the sole option directly.
            // Multiple reducers/abilities still require an explicit order UI.
            if(choices.size()==1){String audit="forced-single-static-ability:"+choices.get(0).getId();if(!researchCallbackAudit.contains(audit))researchCallbackAudit.add(audit);return choices.get(0);}
            if(fullHumanChoices)return sourceOrderChoice("Choose which static ability applies next",choices,a->a.getHostCard(),Object::toString).get(0);
            unsupportedDecision="Unmapped human order of multiple static/cost abilities";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> options,SpellAbility source,String prompt,int count,Map<String,Object> params){
            if(getPlayer()!=local)return super.chooseSpellAbilitiesForEffect(options,source,prompt,count,params);
            if(fullHumanChoices)return optionChoice(prompt,options,count,count,SpellAbility::toString,source);
            JsonObject binding=source==null?null:GENERIC_CHOICE_BINDINGS.get(source.getHostCard().getName());
            if(binding==null || source.hasParam("ShowCurrentCard")){unsupportedDecision="Unmapped human chooseSpellAbilitiesForEffect native prompt binding for "+(source==null?"unknown source":source.getHostCard().getName());throw new UnsupportedOperationException(unsupportedDecision);}
            Set<String> allowed=new HashSet<>();for(var label:binding.getAsJsonArray("labels"))allowed.add(label.getAsString());Set<String> seen=new HashSet<>();
            for(SpellAbility option:options)if(!allowed.contains(option.toString()) || !seen.add(option.toString()))throw new UnsupportedOperationException("Generic choice label is not uniquely bound to the owned source");
            JsonObject context=choiceSource(source);context.add("nativePromptId",binding.get("promptId"));
            return selectChoice("abilities",prompt,options,count,count,false,option->{JsonObject value=new JsonObject();value.addProperty("label",option.toString());return value;},context);
        }

        private void revealViews(List<forge.game.card.CardView> cards,String prompt){
            if(cards.isEmpty())return;
            JsonObject spec=choiceSpec("look",prompt==null?"Look at revealed cards":prompt);int source=resolvingSource();if(source!=0)spec.addProperty("sourceForgeId",source);
            spec.addProperty("min",0);spec.addProperty("max",0);spec.addProperty("repeats",false);
            Set<Integer> seen=new HashSet<>();int ordinal=1;
            for(var view:cards){Card actual=findCard(view.getId());if(actual==null || !seen.add(view.getId()))throw new UnsupportedOperationException("Reveal contains a stale or duplicate object");JsonObject value=new JsonObject();value.addProperty("choiceId",ordinal++);value.addProperty("forgeId",actual.getId());value.addProperty("label",view.getName());value.addProperty("privateToSeat",inputSeat());value.addProperty("identityVisible",true);spec.getAsJsonArray("options").add(value);}
            sharedDecision(spec,values->{if(values==null || !values.isEmpty())throw new IllegalArgumentException("Reveal acknowledgement must not select or move any object");});
        }
        @Override public void reveal(CardCollectionView cards,ZoneType zone,Player owner,String prompt,boolean remember){
            if(getPlayer()!=local){super.reveal(cards,zone,owner,prompt,remember);return;}
            List<forge.game.card.CardView> views=new ArrayList<>();for(Card card:cards)views.add(card.getView());revealViews(views,prompt);
        }
        @Override public void reveal(List<forge.game.card.CardView> cards,ZoneType zone,forge.game.player.PlayerView owner,String prompt,boolean remember){
            if(getPlayer()!=local){super.reveal(cards,zone,owner,prompt,remember);return;}
            revealViews(cards,prompt);
        }
        @Override public String chooseProtectionType(SpellAbility source,List<String> options){
            if(getPlayer()!=local)return super.chooseProtectionType(source,options);
            if(options.stream().allMatch(option->Set.of("white","blue","black","red","green","colorless").contains(option.toLowerCase(Locale.ROOT))))
                return selectChoice("colors","Choose protection",options,1,1,false,color->{JsonObject value=new JsonObject();value.addProperty("color",color.toLowerCase(Locale.ROOT));value.addProperty("label",color);return value;},choiceSource(source)).get(0);
            JsonObject ids=TYPE_ENUM_IDS.getAsJsonObject("CardType");
            JsonObject context=choiceSource(source);context.addProperty("typeKind","CardType");
            List<String> offered=new ArrayList<>(),outside=new ArrayList<>();
            for(String option:options){
                if(ids!=null && ids.has(option.toLowerCase(Locale.ROOT)))offered.add(option);
                else if(option.equals("Stickers"))outside.add(option);
                else throw new UnsupportedOperationException("Unmapped protection type: "+option);
            }
            if(!outside.isEmpty()){context.add("typesAbsentFromInstalledArena",JSON.toJsonTree(outside));researchCallbackAudit.add("Arena protection type catalogue excludes: "+outside);}
            return selectChoice("type","Choose a protection card type",offered,1,1,false,label->{JsonObject value=new JsonObject();value.addProperty("nativeTypeId",ids.get(label.toLowerCase(Locale.ROOT)).getAsInt());value.addProperty("label",label);return value;},context).get(0);
        }
        private JsonObject colorChoiceSource(SpellAbility source){
            JsonObject context=choiceSource(source);
            if(source!=null && (source.getApi()==forge.game.ability.ApiType.Mana || source.getApi()==forge.game.ability.ApiType.ManaReflected))
                context.addProperty("context","mana-color");
            return context;
        }
        private List<forge.card.MagicColor.Color> colorChoice(String prompt,forge.card.ColorSet colors,int minimum,int maximum,boolean colorless,JsonObject context){
            List<forge.card.MagicColor.Color> options=new ArrayList<>(colors.getOrderedColors());
            if(colorless)options.add(forge.card.MagicColor.Color.COLORLESS);
            return selectChoice("colors",prompt,options,minimum,maximum,false,color->{JsonObject value=new JsonObject();value.addProperty("color",color.getName());value.addProperty("label",color.getName());return value;},context);
        }
        @Override public byte chooseColor(String prompt,SpellAbility source,forge.card.ColorSet colors){
            if(getPlayer()!=local)return super.chooseColor(prompt,source,colors);
            if(colors.countColors()<2){researchCallbackAudit.add("forced-color:"+colors.getColor());return colors.getColor();}
            return colorChoice(prompt,colors,1,1,false,colorChoiceSource(source)).get(0).getColorMask();
        }
        @Override public byte chooseColorAllowColorless(String prompt,Card source,forge.card.ColorSet colors){
            if(getPlayer()!=local)return super.chooseColorAllowColorless(prompt,source,colors);
            if(colors.isColorless()){researchCallbackAudit.add("forced-colorless");return 0;}
            JsonObject context=new JsonObject();if(source!=null)context.addProperty("sourceForgeId",source.getId());
            return colorChoice(prompt,colors,1,1,true,context).get(0).getColorMask();
        }
        @Override public forge.card.ColorSet chooseColors(String prompt,SpellAbility source,int minimum,int maximum,forge.card.ColorSet colors){
            if(getPlayer()!=local)return super.chooseColors(prompt,source,minimum,maximum,colors);
            return forge.card.ColorSet.fromEnums(colorChoice(prompt,colors,minimum,maximum,false,colorChoiceSource(source)));
        }
        HeadlessChoiceController(Game g,Player p,LobbyPlayer l){super(g,p,l);}
        @Override public CardCollectionView orderMoveToZoneList(CardCollectionView cards,ZoneType destination,SpellAbility cause){
            // The pinned utility treats legacy GainControl$ True as a defined
            // player while the actual reanimation effect correctly uses its
            // activating player. Keep the Horde's timestamp ordering with its
            // real AI controller instead of asking the survivor to order it.
            if(horde!=null && getPlayer()==local && destination==ZoneType.Battlefield && cause!=null && cause.getActivatingPlayer()==opponent && "True".equals(cause.getParam("GainControl")))
                return opponent.getController().orderMoveToZoneList(cards,destination,cause);
            if(cards.size()<2)return new CardCollection(cards);
            if(getPlayer()==local && automaticExileOrder(cards,destination,cause))return new CardCollection(cards);
            if(getPlayer()==local && automaticGraveyardOrder(destination,cause,getPlayer()))return new CardCollection(cards);
            if(getPlayer()!=local || destination==ZoneType.Graveyard && cards.stream().noneMatch(c->c.isInZone(ZoneType.Library)))return super.orderMoveToZoneList(cards,destination,cause);
            // RepeatEach uses None to order processing (Sylvan Library), not
            // to move cards. Preserve the player's order before its pay/return choices.
            boolean processingOrder=destination==ZoneType.None && cause!=null && cause.getApi()==forge.game.ability.ApiType.RepeatEach;
            if(!processingOrder && destination!=ZoneType.Library && destination!=ZoneType.Graveyard && destination!=ZoneType.Exile && destination!=ZoneType.Battlefield){unsupportedDecision="Unmapped shared ordering destination "+destination;throw new UnsupportedOperationException(unsupportedDecision);}
            JsonObject context=choiceSource(cause);context.addProperty("destination",destination.name());context.addProperty("orderSemantics",processingOrder?"Forge effect processing order; no zone movement or implicit reversal":"Forge effect movement order; no implicit reversal");
            if(processingOrder)context.addProperty("processingOrder",true);
            List<Card> offered=new ArrayList<>();for(Card card:cards)offered.add(card);
            return new CardCollection(selectChoice("order",processingOrder?"Choose the processing order":"Order cards for "+destination.name(),offered,offered.size(),offered.size(),false,c->entityDescription(c,true),context));
        }
        protected JsonObject entityDescription(GameEntity entity,boolean visible){
            JsonObject value=new JsonObject();value.addProperty("privateToSeat",inputSeat());
            if(entity instanceof Card card){value.addProperty("forgeId",card.getId());value.addProperty("entityKind","card");value.addProperty("label",visible?card.getName():"Hidden card");value.addProperty("identityVisible",visible);}
            else if(entity instanceof Player player){value.addProperty("entityKind","player");value.addProperty("targetSeat",seat(player));value.addProperty("label",player==local?"You":player.getName());}
            else throw new UnsupportedOperationException("Unmapped shared entity class "+entity.getClass().getName());
            return value;
        }
        private <T extends GameEntity> List<T> entityChoice(String type,String prompt,Iterable<T> offered,int minimum,int maximum,SpellAbility source,DelayedReveal reveal){
            List<T> options=new ArrayList<>();for(T entity:offered){
                // ChooseSourceEffect supplies negative-id display separators.
                // Its own loop rejects them; they are not selectable objects.
                if(source!=null && source.getApi()==forge.game.ability.ApiType.ChooseSource && entity instanceof Card card && card.getId()>=-4 && card.getId()<=-1 && Set.of("--PERMANENTS:--","--SPELLS ON THE STACK:--","--OBJECTS REFERRED TO ON THE STACK:--","--CARDS IN THE COMMAND ZONE:--").contains(card.getName()))continue;
                options.add(entity);
            }
            JsonObject context=choiceSource(source);JsonArray revealed=new JsonArray();
            // Human Forge temporarily exposes exactly these supplied views to
            // the chooser. They are not added to the public game snapshot.
            if(reveal!=null)for(var card:reveal.getCards()){JsonObject value=new JsonObject();value.addProperty("forgeId",card.getId());value.addProperty("label",card.getName());value.addProperty("privateToSeat",inputSeat());revealed.add(value);}
            context.add("revealed",revealed);
            return selectChoice(type,prompt,options,Math.min(minimum,options.size()),Math.min(maximum,options.size()),false,e->entityDescription(e,true),context);
        }
        @Override public <T extends GameEntity> T chooseSingleEntityForEffect(forge.util.collect.FCollectionView<T> entities,DelayedReveal reveal,SpellAbility source,String prompt,boolean optional,Player related,Map<String,Object> params){
            if(getPlayer()!=local || (source!=null && source.getApi()==forge.game.ability.ApiType.InternalLegendaryRule))return super.chooseSingleEntityForEffect(entities,reveal,source,prompt,optional,related,params);
            List<T> chosen=entityChoice("entities",prompt,entities,optional?0:1,1,source,reveal);return chosen.isEmpty()?null:chosen.get(0);
        }
        @Override public <T extends GameEntity> List<T> chooseEntitiesForEffect(forge.util.collect.FCollectionView<T> entities,int minimum,int maximum,DelayedReveal reveal,SpellAbility source,String prompt,Player related,Map<String,Object> params){
            if(getPlayer()!=local)return super.chooseEntitiesForEffect(entities,minimum,maximum,reveal,source,prompt,related,params);
            return entityChoice("entities",prompt,entities,minimum,maximum,source,reveal);
        }
        @Override public Card chooseSingleCardForZoneChange(ZoneType destination,List<ZoneType> origins,SpellAbility source,CardCollection cards,DelayedReveal reveal,String prompt,boolean optional,Player related){
            if(getPlayer()!=local)return super.chooseSingleCardForZoneChange(destination,origins,source,cards,reveal,prompt,optional,related);
            List<Card> chosen=entityChoice("cards-zone",prompt,cards,optional?0:1,1,source,reveal);return chosen.isEmpty()?null:chosen.get(0);
        }
        @Override public List<Card> chooseCardsForZoneChange(ZoneType destination,List<ZoneType> origins,SpellAbility source,CardCollection cards,int minimum,int maximum,DelayedReveal reveal,String prompt,Player related){
            if(getPlayer()!=local)return super.chooseCardsForZoneChange(destination,origins,source,cards,minimum,maximum,reveal,prompt,related);
            return entityChoice("cards-zone",prompt,cards,minimum,maximum,source,reveal);
        }
        @Override public CardCollectionView chooseCardsForEffect(CardCollectionView cards,SpellAbility source,String prompt,int minimum,int maximum,boolean optional,Map<String,Object> params){
            if(getPlayer()!=local)return super.chooseCardsForEffect(cards,source,prompt,minimum,maximum,optional,params);
            return new CardCollection(entityChoice("cards-effect",prompt,cards,optional?0:minimum,maximum,source,null));
        }
        @Override public CardCollectionView choosePermanentsToSacrifice(SpellAbility source,int minimum,int maximum,CardCollectionView cards,String prompt){
            if(getPlayer()!=local)return super.choosePermanentsToSacrifice(source,minimum,maximum,cards,prompt);
            return new CardCollection(entityChoice("sacrifice",prompt,cards,minimum,maximum,source,null));
        }
        @Override public CardCollection chooseCardsToDiscardFrom(Player player,SpellAbility source,CardCollection cards,int minimum,int maximum,DelayedReveal reveal){
            if(getPlayer()!=local)return super.chooseCardsToDiscardFrom(player,source,cards,minimum,maximum,reveal);
            List<Card> offered=new ArrayList<>();for(Card card:cards)offered.add(card);
            JsonObject context=choiceSource(source);JsonArray revealed=new JsonArray();
            Set<Integer> visible=new HashSet<>();
            if(reveal!=null)for(CardView card:reveal.getCards()){
                visible.add(card.getId());
                JsonObject value=new JsonObject();value.addProperty("forgeId",card.getId());value.addProperty("label",card.getName());value.addProperty("privateToSeat",inputSeat());revealed.add(value);
            }
            context.add("revealed",revealed);
            return new CardCollection(selectChoice("discard-effect","Choose cards to discard",offered,Math.min(minimum,offered.size()),Math.min(maximum,offered.size()),false,c->entityDescription(c,player==local || visible.contains(c.getId())),context));
        }
        @Override public CardCollectionView chooseCardsToDiscardFrom(Player player,SpellAbility source,CardCollection cards,int minimum,int maximum){
            if(getPlayer()!=local)return super.chooseCardsToDiscardFrom(player,source,cards,minimum,maximum);
            return chooseCardsToDiscardFrom(player,source,cards,minimum,maximum,null);
        }
        @Override public org.apache.commons.lang3.tuple.ImmutablePair<CardCollection,CardCollection> arrangeForScry(CardCollection cards){if(getPlayer()!=local)return super.arrangeForScry(cards);return partitionChoice(cards,"bottom");}
        @Override public org.apache.commons.lang3.tuple.ImmutablePair<CardCollection,CardCollection> arrangeForSurveil(CardCollection cards){if(getPlayer()!=local)return super.arrangeForSurveil(cards);return partitionChoice(cards,"graveyard");}
        @Override public List<forge.game.spellability.AbilitySub> chooseModeForAbility(SpellAbility source,List<forge.game.spellability.AbilitySub> modes,int minimum,int maximum,boolean repeats){
            if(getPlayer()!=local)return super.chooseModeForAbility(source,modes,minimum,maximum,repeats);
            JsonObject context=new JsonObject();context.addProperty("sourceForgeId",source.getHostCard().getId());
            JsonObject binding=MODAL_BINDINGS.get(source.getHostCard().getName());Map<String,Integer> nativeModes=new HashMap<>();
            if(binding!=null){context.add("nativeParentAbilityId",binding.get("parentAbilityId"));for(JsonElement mode:binding.getAsJsonArray("choices")){JsonObject value=mode.getAsJsonObject();nativeModes.put(value.get("forgeDescription").getAsString(),value.get("nativeAbilityId").getAsInt());}}
            return selectChoice("modes","Choose modes for "+source.getHostCard().getName(),modes,minimum,maximum,repeats,mode->{
                JsonObject value=new JsonObject();String label=mode.toString();value.addProperty("label",label);
                String key=java.text.Normalizer.normalize(label,java.text.Normalizer.Form.NFKC).replaceAll("\\s+"," ").trim();
                if(nativeModes.containsKey(key))value.addProperty("nativeAbilityId",nativeModes.get(key));return value;
            },context);
        }
        @Override public int chooseNumber(SpellAbility source,String prompt,int minimum,int maximum){if(getPlayer()!=local)return super.chooseNumber(source,prompt,minimum,maximum);return numberChoice(source,prompt,minimum,maximum);}
        @Override public CounterType chooseCounterType(List<CounterType> types,SpellAbility source,String prompt,Map<String,Object> params){
            if(getPlayer()!=local)return super.chooseCounterType(types,source,prompt,params);
            if(types.size()==1){researchCallbackAudit.add("forced-counter-type:"+counterKey(types.get(0)));return types.get(0);}
            return selectChoice("counter-type",prompt,types,1,1,false,type->{JsonObject value=new JsonObject();value.addProperty("counterType",counterKey(type));value.addProperty("label",type.getName());return value;},choiceSource(source)).get(0);
        }
        @Override public int chooseNumber(SpellAbility source,String prompt,int minimum,int maximum,Map<String,Object> params){if(getPlayer()!=local)return super.chooseNumber(source,prompt,minimum,maximum,params);return numberChoice(source,prompt,minimum,maximum);}
        @Override public int chooseNumber(SpellAbility source,String prompt,List<Integer> offered,Player related){
            if(getPlayer()!=local)return super.chooseNumber(source,prompt,offered,related);
            return selectChoice("number-options",prompt,offered,1,1,false,n->{JsonObject value=new JsonObject();value.addProperty("number",n);value.addProperty("label",n.toString());return value;}).get(0);
        }
        protected final Map<SpellAbility,Boolean> coinCalls=new IdentityHashMap<>();
        private boolean callCoin(SpellAbility source,String prompt){
            boolean heads=autoChooseReplacementEffects || optionChoice(prompt,List.of(true,false),1,1,v->v?"Heads":"Tails",source).get(0);
            coinCalls.put(source,heads);return heads;
        }
        @Override public boolean chooseBinary(SpellAbility source,String prompt,PlayerController.BinaryChoiceType type,Boolean defaultChoice){if(getPlayer()!=local)return super.chooseBinary(source,prompt,type,defaultChoice);return type==PlayerController.BinaryChoiceType.HeadsOrTails?callCoin(source,prompt):booleanChoice(source,prompt,type.name());}
        @Override public boolean chooseBinary(SpellAbility source,String prompt,PlayerController.BinaryChoiceType type,Map<String,Object> params){if(getPlayer()!=local)return super.chooseBinary(source,prompt,type,params);return type==PlayerController.BinaryChoiceType.HeadsOrTails?callCoin(source,prompt):booleanChoice(source,prompt,type.name());}
        @Override public boolean confirmAction(SpellAbility sa,PlayerActionConfirmMode mode,String message,List<String> options,Card host,Map<String,Object> params){
            if(getPlayer()!=local || (commanderGame() && mode==PlayerActionConfirmMode.ChangeZoneToAltDestination && (sa==null?host:sa.getHostCard())!=null && (sa==null?host:sa.getHostCard()).isRealCommander()))return super.confirmAction(sa,mode,message,options,host,params);
            return booleanChoice(sa,message,mode==null?"effect-confirmation":mode.name());
        }
    }
    static class ResearchStrictController extends HeadlessChoiceController {
        ResearchStrictController(forge.game.Game g,forge.game.player.Player p,forge.LobbyPlayer l){super(g,p,l);}
        // Forge 2.0.16 added sticker callbacks. Stickers are outside our Arena
        // catalogue; never inherit the AI's answer for a human if one appears.
        @Override public Card chooseCardToKeepStickers(CardCollectionView cards){
            if(getPlayer()!=local)return super.chooseCardToKeepStickers(cards);
            unsupportedDecision="Stickers are outside the Arena-only card pool";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.sticker.Sticker chooseSticker(List<forge.game.card.sticker.Sticker> choices,Card card,SpellAbility ability,boolean optional){
            if(getPlayer()!=local)return super.chooseSticker(choices,card,ability,optional);
            unsupportedDecision="Stickers are outside the Arena-only card pool";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public int chooseStickerNamePosition(forge.game.card.sticker.Sticker sticker,Card card){
            if(getPlayer()!=local)return super.chooseStickerNamePosition(sticker,card);
            unsupportedDecision="Stickers are outside the Arena-only card pool";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean applyManaToCost(forge.game.mana.ManaCostBeingPaid a0,forge.game.spellability.SpellAbility a1,java.lang.String a2,forge.game.mana.ManaConversionMatrix a3,boolean a4) {
            if(getPlayer()!=local){return super.applyManaToCost(a0,a1,a2,a3,a4);}
            if(fullHumanChoices)return payHumanMana(a0,a1,a4,a3);
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.applyManaToCost(forge.game.mana.ManaCostBeingPaid,forge.game.spellability.SpellAbility,java.lang.String,forge.game.mana.ManaConversionMatrix,boolean)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean chooseCardsPile(forge.game.spellability.SpellAbility a0,forge.game.card.CardCollectionView a1,forge.game.card.CardCollectionView a2,java.lang.String a3) {
            if(getPlayer()!=local){return super.chooseCardsPile(a0,a1,a2,a3);}
            if(!Set.of("False","True","One").contains(a3))throw new UnsupportedOperationException("Unknown Forge pile visibility "+a3);
            List<CardCollectionView> piles=List.of(a1,a2);JsonObject context=choiceSource(a0);JsonArray revealed=new JsonArray();
            for(int i=0;i<2;i++)if(a3.equals("False") || i==1 && a3.equals("One"))for(Card card:piles.get(i))revealed.add(entityDescription(card,true));
            context.add("revealed",revealed);
            int chosen=selectChoice("piles","Choose a pile",List.of(0,1),1,1,false,index->{
                JsonObject option=new JsonObject();option.addProperty("label","Pile "+(index+1));
                option.addProperty("faceDown",a3.equals("True") || index==0 && a3.equals("One"));
                JsonArray ids=new JsonArray();for(Card card:piles.get(index))ids.add(card.getId());option.add("forgeIds",ids);return option;
            },context).get(0);
            return chosen==0;
        }
        @Override public boolean chooseFlipResult(forge.game.spellability.SpellAbility a0,forge.game.player.Player a1,boolean a2) {
            if(getPlayer()!=local){return super.chooseFlipResult(a0,a1,a2);}
            if(!a2)return optionChoice("Choose the coin result to keep",List.of(true,false),1,1,v->v?"Heads":"Tails",a0).get(0);
            boolean keepWin=autoChooseReplacementEffects || optionChoice("Choose the coin result to keep",List.of(true,false),1,1,v->v?"Keep winning flip":"Keep losing flip",a0).get(0);
            boolean call=coinCalls.getOrDefault(a0,true);return keepWin?call:!call;
        }
        @Override public boolean chooseTargetsFor(forge.game.spellability.SpellAbility a0) {
            if(getPlayer()!=local){return super.chooseTargetsFor(a0);}
            // Forge setupTargets visits each targeting subability separately.
            // Do not announce/pay again or let the AI choose a human target.
            return selectHumanTargetsForPart(a0);
        }
        @Override public boolean confirmBidAction(forge.game.spellability.SpellAbility a0,forge.game.player.PlayerActionConfirmMode a1,java.lang.String a2,int a3,forge.game.player.Player a4) {
            if(getPlayer()!=local){return super.confirmBidAction(a0,a1,a2,a3,a4);}
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.confirmBidAction(forge.game.spellability.SpellAbility,forge.game.player.PlayerActionConfirmMode,java.lang.String,int,forge.game.player.Player)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean confirmPayment(forge.game.cost.CostPart a0,java.lang.String a1,forge.game.spellability.SpellAbility a2) {
            if(getPlayer()!=local){return super.confirmPayment(a0,a1,a2);}
            if(fullHumanChoices)return booleanChoice(a2,a1,"cost-confirmation");
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.confirmPayment(forge.game.cost.CostPart,java.lang.String,forge.game.spellability.SpellAbility)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean confirmStaticApplication(forge.game.card.Card a0,forge.game.player.PlayerActionConfirmMode a1,java.lang.String a2,java.lang.String a3) {
            if(getPlayer()!=local){return super.confirmStaticApplication(a0,a1,a2,a3);}
            if(fullHumanChoices)return booleanChoice(null,a3==null?a2:a3,"static-application");
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.confirmStaticApplication(forge.game.card.Card,forge.game.player.PlayerActionConfirmMode,java.lang.String,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean confirmTrigger(forge.game.trigger.WrappedAbility a0) {
            if(getPlayer()!=local){return super.confirmTrigger(a0);}
            if(fullHumanChoices)return booleanChoice(a0,"Use "+a0.getHostCard().getName()+": "+a0.toString(),"optional-trigger");
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.confirmTrigger(forge.game.trigger.WrappedAbility)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean payCombatCost(forge.game.card.Card a0,forge.game.cost.Cost a1,forge.game.spellability.SpellAbility a2,java.lang.String a3) {
            if(getPlayer()!=local){return super.payCombatCost(a0,a1,a2,a3);}
            if(fullHumanChoices)return forge.game.player.PlaySpellAbility.payCostDuringAbilityResolve(this,local,a1,a2,a3);
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.payCombatCost(forge.game.card.Card,forge.game.cost.Cost,forge.game.spellability.SpellAbility,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean payCostDuringRoll(forge.game.cost.Cost a0,forge.game.spellability.SpellAbility a1) {
            if(getPlayer()!=local){return super.payCostDuringRoll(a0,a1);}
            if(fullHumanChoices)return forge.game.player.PlaySpellAbility.payCostDuringAbilityResolve(this,local,a0,a1,null);
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.payCostDuringRoll(forge.game.cost.Cost,forge.game.spellability.SpellAbility)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean payCostToPreventEffect(forge.game.cost.Cost a0,forge.game.spellability.SpellAbility a1,boolean a2,forge.util.collect.FCollectionView<forge.game.player.Player> a3) {
            if(getPlayer()!=local){return super.payCostToPreventEffect(a0,a1,a2,a3);}
            if(fullHumanChoices){
                // Normal spell mana costs auto-pay; an "unless" cost is a
                // separate optional decision and must first obtain consent.
                // Mana-only prevention costs otherwise auto-confirm during
                // auto-tap. Life and selected costs have their own human prompt.
                if(a0.isOnlyManaCost() && !booleanChoice(a1,"Pay "+a0+" for "+a1.getHostCard().getName()+"?","unless-payment"))return false;
                return forge.game.player.PlaySpellAbility.payCostDuringAbilityResolve(this,local,a0,a1,null);
            }
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.payCostToPreventEffect(forge.game.cost.Cost,forge.game.spellability.SpellAbility,boolean,forge.util.collect.FCollectionView<forge.game.player.Player>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean playSaFromPlayEffect(forge.game.spellability.SpellAbility a0) {
            if(getPlayer()!=local){return super.playSaFromPlayEffect(a0);}
            if(fullHumanChoices)return forge.game.player.PlaySpellAbility.playSpellAbility(this,local,a0);
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.playSaFromPlayEffect(forge.game.spellability.SpellAbility)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public boolean willPutCardOnTop(forge.game.card.Card a0) {
            if(getPlayer()!=local){return super.willPutCardOnTop(a0);}
            unsupportedDecision="Unmapped human callback: public boolean forge.ai.PlayerControllerAi.willPutCardOnTop(forge.game.card.Card)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.card.ICardFace chooseSingleCardFace(forge.game.spellability.SpellAbility a0,java.lang.String a1,java.util.function.Predicate<forge.card.ICardFace> a2,java.lang.String a3) {
            if(getPlayer()!=local){return super.chooseSingleCardFace(a0,a1,a2,a3);}
            unsupportedDecision="Unmapped human callback: public forge.card.ICardFace forge.ai.PlayerControllerAi.chooseSingleCardFace(forge.game.spellability.SpellAbility,java.lang.String,java.util.function.Predicate<forge.card.ICardFace>,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.card.ICardFace chooseSingleCardFace(forge.game.spellability.SpellAbility a0,java.util.List<forge.card.ICardFace> a1,java.lang.String a2) {
            if(getPlayer()!=local){return super.chooseSingleCardFace(a0,a1,a2);}
            unsupportedDecision="Unmapped human callback: public forge.card.ICardFace forge.ai.PlayerControllerAi.chooseSingleCardFace(forge.game.spellability.SpellAbility,java.util.List<forge.card.ICardFace>,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.PlanarDice choosePDRollToIgnore(java.util.List<forge.game.PlanarDice> a0) {
            if(getPlayer()!=local){return super.choosePDRollToIgnore(a0);}
            unsupportedDecision="Unmapped human callback: public forge.game.PlanarDice forge.ai.PlayerControllerAi.choosePDRollToIgnore(java.util.List<forge.game.PlanarDice>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.ability.effects.RollDiceEffect.DieRollResult chooseRollToSwap(java.util.List<forge.game.ability.effects.RollDiceEffect.DieRollResult> a0) {
            if(getPlayer()!=local){return super.chooseRollToSwap(a0);}
            unsupportedDecision="Unmapped human callback: public forge.game.ability.effects.RollDiceEffect$DieRollResult forge.ai.PlayerControllerAi.chooseRollToSwap(java.util.List<forge.game.ability.effects.RollDiceEffect$DieRollResult>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardCollection chooseCardsForEffectMultiple(java.util.Map<java.lang.String, forge.game.card.CardCollection> a0,forge.game.spellability.SpellAbility a1,java.lang.String a2,boolean a3) {
            if(getPlayer()!=local){return super.chooseCardsForEffectMultiple(a0,a1,a2,a3);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardCollection forge.ai.PlayerControllerAi.chooseCardsForEffectMultiple(java.util.Map<java.lang.String, forge.game.card.CardCollection>,forge.game.spellability.SpellAbility,java.lang.String,boolean)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardCollection orderAttackers(forge.game.card.Card a0,forge.game.card.CardCollection a1) {
            if(getPlayer()!=local){return super.orderAttackers(a0,a1);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardCollection forge.ai.PlayerControllerAi.orderAttackers(forge.game.card.Card,forge.game.card.CardCollection)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardCollection orderBlocker(forge.game.card.Card a0,forge.game.card.Card a1,forge.game.card.CardCollection a2) {
            if(getPlayer()!=local){return super.orderBlocker(a0,a1,a2);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardCollection forge.ai.PlayerControllerAi.orderBlocker(forge.game.card.Card,forge.game.card.Card,forge.game.card.CardCollection)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardCollection orderBlockers(forge.game.card.Card a0,forge.game.card.CardCollection a1) {
            if(getPlayer()!=local){return super.orderBlockers(a0,a1);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardCollection forge.ai.PlayerControllerAi.orderBlockers(forge.game.card.Card,forge.game.card.CardCollection)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardCollectionView chooseCardsForCost(forge.game.card.CardCollectionView a0,forge.game.spellability.SpellAbility a1,forge.game.cost.CostPartWithList a2,int a3,boolean a4,java.lang.String a5) {
            if(getPlayer()!=local){return super.chooseCardsForCost(a0,a1,a2,a3,a4,a5);}
            if(a3<0 || a3>a0.size())return null;
            if(a4 && !booleanChoice(a1,a5,"optional-card-cost"))return null;
            List<Card> offered=new ArrayList<>();for(Card card:a0)offered.add(card);
            return new CardCollection(selectChoice("cards-effect",a5,offered,a3,a3,false,c->entityDescription(c,true),choiceSource(a1)));
        }
        @Override public CardCollectionView chooseCardsToDelve(int genericAmount,CardCollection graveyard) {
            if(getPlayer()!=local)return super.chooseCardsToDelve(genericAmount,graveyard);
            int maximum=Math.min(Math.max(0,genericAmount),graveyard.size());
            if(maximum==0)return CardCollection.EMPTY;
            List<Card> offered=new ArrayList<>();for(Card card:graveyard)offered.add(card);
            // CostAdjustment asks this callback even for its test-only cost
            // estimate. Any eligible subset of this size reduces the same
            // generic amount; the original test flag prevents zone movement.
            // This estimate must never become the player's actual selection.
            if(actionProbeDepth>0)return new CardCollection(offered.subList(0,maximum));
            JsonObject context=new JsonObject();context.addProperty("destination","Exile");context.addProperty("paymentKind","delve");
            return new CardCollection(selectChoice("cards-effect","Choose cards to exile for delve",offered,0,maximum,false,c->entityDescription(c,true),context));
        }
        @Override public forge.game.card.CardCollectionView chooseCardsToDiscardUnlessType(int a0,forge.game.card.CardCollectionView a1,java.lang.String[] a2,forge.game.spellability.SpellAbility a3) {
            if(getPlayer()!=local){return super.chooseCardsToDiscardUnlessType(a0,a1,a2,a3);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardCollectionView forge.ai.PlayerControllerAi.chooseCardsToDiscardUnlessType(int,forge.game.card.CardCollectionView,java.lang.String[],forge.game.spellability.SpellAbility)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardCollectionView chooseCardsToRevealFromHand(int a0,int a1,forge.game.card.CardCollectionView a2) {
            if(getPlayer()!=local){return super.chooseCardsToRevealFromHand(a0,a1,a2);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardCollectionView forge.ai.PlayerControllerAi.chooseCardsToRevealFromHand(int,int,forge.game.card.CardCollectionView)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardCollectionView choosePermanentsToDestroy(forge.game.spellability.SpellAbility a0,int a1,int a2,forge.game.card.CardCollectionView a3,java.lang.String a4) {
            if(getPlayer()!=local){return super.choosePermanentsToDestroy(a0,a1,a2,a3,a4);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardCollectionView forge.ai.PlayerControllerAi.choosePermanentsToDestroy(forge.game.spellability.SpellAbility,int,int,forge.game.card.CardCollectionView,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.card.CardState chooseSingleCardState(forge.game.spellability.SpellAbility a0,java.util.List<forge.game.card.CardState> a1,java.lang.String a2,java.util.Map<java.lang.String, java.lang.Object> a3) {
            if(getPlayer()!=local){return super.chooseSingleCardState(a0,a1,a2,a3);}
            unsupportedDecision="Unmapped human callback: public forge.game.card.CardState forge.ai.PlayerControllerAi.chooseSingleCardState(forge.game.spellability.SpellAbility,java.util.List<forge.game.card.CardState>,java.lang.String,java.util.Map<java.lang.String, java.lang.Object>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.mana.Mana chooseManaFromPool(java.util.List<forge.game.mana.Mana> a0) {
            if(getPlayer()!=local){return super.chooseManaFromPool(a0);}
            if(fullHumanChoices){
                if(a0.isEmpty())return null;
                // Match PlayerControllerHuman's default; the chooser is only
                // requested under its explicit ChooseManaPoolShard control.
                if(actionProbeDepth>0 || !isFullControl(PlayerController.FullControlFlag.ChooseManaPoolShard))return a0.get(0);
                List<forge.game.mana.Mana> offered=new ArrayList<>();var counts=new IdentityHashMap<forge.game.mana.Mana,Integer>();
                for(var mana:a0){if(!counts.containsKey(mana))offered.add(mana);counts.merge(mana,1,Integer::sum);}
                if(offered.isEmpty())return null;if(offered.size()==1)return offered.get(0);
                return optionChoice("Choose mana to spend",offered,1,1,m->{String color=switch(m.getColor()){case 0,32->"Colorless";case 1->"White";case 2->"Blue";case 4->"Black";case 8->"Red";case 16->"Green";default->throw new UnsupportedOperationException("Unmapped mana color");};return color+" mana from "+m.getSourceCard().getName()+(m.isRestricted()?" (restricted)":"")+(m.isSnow()?" (snow)":"")+" â€” "+counts.get(m)+" available";},null).get(0);
            }
            unsupportedDecision="Unmapped human callback: public forge.game.mana.Mana forge.ai.PlayerControllerAi.chooseManaFromPool(java.util.List<forge.game.mana.Mana>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.player.Player choosePlayerToAssistPayment(forge.util.collect.FCollectionView<forge.game.player.Player> a0,forge.game.spellability.SpellAbility a1,java.lang.String a2,int a3) {
            if(getPlayer()!=local){return super.choosePlayerToAssistPayment(a0,a1,a2,a3);}
            unsupportedDecision="Unmapped human callback: public forge.game.player.Player forge.ai.PlayerControllerAi.choosePlayerToAssistPayment(forge.util.collect.FCollectionView<forge.game.player.Player>,forge.game.spellability.SpellAbility,java.lang.String,int)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.replacement.ReplacementEffect chooseSingleReplacementEffect(java.util.List<forge.game.replacement.ReplacementEffect> a0) {
            if(getPlayer()!=local){return super.chooseSingleReplacementEffect(a0);}
            if(fullHumanChoices){
                if(a0.size()==1)return a0.get(0);
                if(autoChooseReplacementEffects){
                    // Explicit native automation preference: reuse the pinned
                    // Forge chooser, including prevention/regeneration priority.
                    // This does not claim Arena's server-side ranking heuristic.
                    var chosen=super.chooseSingleReplacementEffect(a0);
                    if(!a0.contains(chosen))throw new UnsupportedOperationException("Automatic replacement chose an unoffered effect");
                    researchCallbackAudit.add("auto-replacement:"+chosen.getHostCard().getName());
                    return chosen;
                }
                return sourceOrderChoice("Choose which replacement applies next",a0,e->e.getHostCard(),Object::toString).get(0);
            }
            // Original Human controller returns the sole offered effect before
            // considering remembered order or opening its replacement picker.
            // Competing effects are still an explicit unsupported human choice.
            if(a0.size()==1){String audit="forced-single-replacement:"+a0.get(0).getHostCard().getId();if(!researchCallbackAudit.contains(audit))researchCallbackAudit.add(audit);return a0.get(0);}
            unsupportedDecision="Unmapped human callback: public forge.game.replacement.ReplacementEffect forge.ai.PlayerControllerAi.chooseSingleReplacementEffect(java.util.List<forge.game.replacement.ReplacementEffect>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.spellability.SpellAbility chooseSingleSpellForEffect(java.util.List<forge.game.spellability.SpellAbility> a0,forge.game.spellability.SpellAbility a1,java.lang.String a2,java.util.Map<java.lang.String, java.lang.Object> a3) {
            if(getPlayer()!=local){return super.chooseSingleSpellForEffect(a0,a1,a2,a3);}
            if(fullHumanChoices){if(a0.isEmpty())return null;if(a0.size()==1)return a0.get(0);return optionChoice(a2,a0,1,1,SpellAbility::toString,a1).get(0);}
            unsupportedDecision="Unmapped human callback: public forge.game.spellability.SpellAbility forge.ai.PlayerControllerAi.chooseSingleSpellForEffect(java.util.List<forge.game.spellability.SpellAbility>,forge.game.spellability.SpellAbility,java.lang.String,java.util.Map<java.lang.String, java.lang.Object>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.spellability.TargetChoices chooseNewTargetsFor(forge.game.spellability.SpellAbility a0,java.util.function.Predicate<forge.game.GameObject> a1,boolean a2) {
            if(getPlayer()!=local){return super.chooseNewTargetsFor(a0,a1,a2);}
            if(fullHumanChoices){
                SpellAbility ability=a0 instanceof forge.game.trigger.WrappedAbility wrapper?wrapper.getWrappedAbility():a0;
                if(!ability.usesTargeting())return null;
                if(ability.isDividedAsYouChoose())throw new UnsupportedOperationException("Retargeting a divided allocation needs its original allocation interface");
                if(a2 && !booleanChoice(a0,"Choose new targets for "+ability.getHostCard().getName()+"?","retarget-copy"))return null;
                var previous=ability.getTargets().clone();ability.resetTargets();
                if(selectHumanTargetsForPart(ability,a1,previous.size()))return ability.getTargets();
                ability.setTargets(previous);return null;
            }
            unsupportedDecision="Unmapped human callback: public forge.game.spellability.TargetChoices forge.ai.PlayerControllerAi.chooseNewTargetsFor(forge.game.spellability.SpellAbility,java.util.function.Predicate<forge.game.GameObject>,boolean)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public forge.game.zone.PlayerZone chooseStartingHand(java.util.List<forge.game.zone.PlayerZone> a0) {
            if(getPlayer()!=local){return super.chooseStartingHand(a0);}
            unsupportedDecision="Unmapped human callback: public forge.game.zone.PlayerZone forge.ai.PlayerControllerAi.chooseStartingHand(java.util.List<forge.game.zone.PlayerZone>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public int chooseNumberForCostReduction(forge.game.spellability.SpellAbility a0,int a1,int a2) {
            if(getPlayer()!=local){return super.chooseNumberForCostReduction(a0,a1,a2);}
            unsupportedDecision="Unmapped human callback: public int forge.ai.PlayerControllerAi.chooseNumberForCostReduction(forge.game.spellability.SpellAbility,int,int)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public int chooseNumberForKeywordCost(forge.game.spellability.SpellAbility a0,forge.game.cost.Cost a1,forge.game.keyword.KeywordInterface a2,java.lang.String a3,int a4) {
            if(getPlayer()!=local){return super.chooseNumberForKeywordCost(a0,a1,a2,a3,a4);}
            if(fullHumanChoices)return numberChoice(a0,a3,0,a4);
            unsupportedDecision="Unmapped human callback: public int forge.ai.PlayerControllerAi.chooseNumberForKeywordCost(forge.game.spellability.SpellAbility,forge.game.cost.Cost,forge.game.keyword.KeywordInterface,java.lang.String,int)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public int chooseSprocket(forge.game.card.Card a0,java.util.List<java.lang.Integer> a1) {
            if(getPlayer()!=local){return super.chooseSprocket(a0,a1);}
            unsupportedDecision="Unmapped human callback: public int forge.ai.PlayerControllerAi.chooseSprocket(forge.game.card.Card,java.util.List<java.lang.Integer>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.lang.Integer announceRequirements(forge.game.spellability.SpellAbility a0,int a1,int a2,java.lang.String a3) {
            if(getPlayer()!=local){return super.announceRequirements(a0,a1,a2,a3);}
            if(fullHumanChoices){
                if("X".equals(a3) && a0.getPayCosts()!=null){Integer max=a0.getPayCosts().getMaxForNonManaX(a0,getPlayer(),false);if(max!=null)a2=Math.min(a2,max);}
                return a1>a2?null:numberChoice(a0,"Choose "+a3+" for "+a0.getHostCard().getName(),a1,a2,"X".equals(a3)?"announce-x":null);
            }
            unsupportedDecision="Unmapped human callback: public java.lang.Integer forge.ai.PlayerControllerAi.announceRequirements(forge.game.spellability.SpellAbility,int,int,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.lang.Integer chooseRollToIgnore(java.util.List<java.lang.Integer> a0) {
            if(getPlayer()!=local){return super.chooseRollToIgnore(a0);}
            unsupportedDecision="Unmapped human callback: public java.lang.Integer forge.ai.PlayerControllerAi.chooseRollToIgnore(java.util.List<java.lang.Integer>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        private static String dieLabel(DieRollResult roll){
            return "d"+roll.getSides()+" rolled "+roll.getNaturalValue()+
                (roll.getNaturalValue()==roll.getModifiedValue()?"":" (now "+roll.getModifiedValue()+")");
        }
        @Override public DieRollResult chooseRollToModify(List<DieRollResult> rolls) {
            if(getPlayer()!=local)return super.chooseRollToModify(rolls);
            if(fullHumanChoices)return optionChoice("Choose a roll to modify",rolls,0,1,ResearchStrictController::dieLabel,null).stream().findFirst().orElse(null);
            unsupportedDecision="Unmapped human callback: chooseRollToModify";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public StaticAbility chooseAbilityToModifyWith(List<StaticAbility> abilities,String prompt) {
            if(getPlayer()!=local)return super.chooseAbilityToModifyWith(abilities,prompt);
            if(fullHumanChoices)return optionChoice(prompt,abilities,0,1,a->a.getHostCard().getName()+" — "+a,null).stream().findFirst().orElse(null);
            unsupportedDecision="Unmapped human callback: chooseAbilityToModifyWith";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public Object vote(SpellAbility source,String prompt,List<Object> options,com.google.common.collect.ListMultimap<Object,Player> votes,Player voter,boolean optional) {
            if(getPlayer()!=local)return super.vote(source,prompt,options,votes,voter,optional);
            List<Object> selected=optionChoice(prompt,options,optional?0:1,1,option->{
                String label=option instanceof SpellAbility?((SpellAbility)option).getDescription():option instanceof Card?((Card)option).getName():option.toString();
                // Secret ballots must not expose earlier voters' choices.
                if(!source.hasParam("Secretly"))label+=" ("+votes.get(option).size()+" votes so far)";
                return label;
            },source);
            return selected.isEmpty()?null:selected.get(0);
        }
        @Override public java.lang.String chooseCardName(forge.game.spellability.SpellAbility a0,java.util.List<forge.card.ICardFace> a1,java.lang.String a2) {
            if(getPlayer()!=local){return super.chooseCardName(a0,a1,a2);}
            if(fullHumanChoices)return cardNameChoice(a0,a1,a2);
            unsupportedDecision="Unmapped human callback: public java.lang.String forge.ai.PlayerControllerAi.chooseCardName(forge.game.spellability.SpellAbility,java.util.List<forge.card.ICardFace>,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.lang.String chooseCardName(forge.game.spellability.SpellAbility a0,java.util.function.Predicate<forge.card.ICardFace> a1,java.lang.String a2,java.lang.String a3) {
            if(getPlayer()!=local){return super.chooseCardName(a0,a1,a2,a3);}
            if(fullHumanChoices){
                if(CARD_NAME_FACES.isEmpty())for(var paper:FModel.getMagicDb().getCommonCards().getUniqueCards())for(var face:paper.getRules().getAllFaces())if(CARD_NAME_IDS.containsKey(face.getName()))CARD_NAME_FACES.putIfAbsent(face.getName(),face);
                List<forge.card.ICardFace> faces=new ArrayList<>();for(var face:CARD_NAME_FACES.values())if(a1.test(face))faces.add(face);
                return cardNameChoice(a0,faces,a3==null?a2:a3);
            }
            unsupportedDecision="Unmapped human callback: public java.lang.String forge.ai.PlayerControllerAi.chooseCardName(forge.game.spellability.SpellAbility,java.util.function.Predicate<forge.card.ICardFace>,java.lang.String,java.lang.String)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.lang.String chooseKeywordForPump(java.util.List<java.lang.String> a0,forge.game.spellability.SpellAbility a1,java.lang.String a2,forge.game.card.Card a3) {
            if(getPlayer()!=local){return super.chooseKeywordForPump(a0,a1,a2,a3);}
            if(a0.isEmpty())return null;
            return optionChoice(a2,a0,1,1,keyword->keyword,a1).get(0);
        }
        @Override public java.lang.String chooseRollSwapValue(java.util.List<java.lang.String> a0,java.lang.Integer a1,int a2,int a3) {
            if(getPlayer()!=local){return super.chooseRollSwapValue(a0,a1,a2,a3);}
            unsupportedDecision="Unmapped human callback: public java.lang.String forge.ai.PlayerControllerAi.chooseRollSwapValue(java.util.List<java.lang.String>,java.lang.Integer,int,int)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.lang.String chooseSector(forge.game.card.Card a0,java.lang.String a1,java.util.List<java.lang.String> a2) {
            if(getPlayer()!=local){return super.chooseSector(a0,a1,a2);}
            unsupportedDecision="Unmapped human callback: public java.lang.String forge.ai.PlayerControllerAi.chooseSector(forge.game.card.Card,java.lang.String,java.util.List<java.lang.String>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.lang.String chooseSomeType(java.lang.String a0,forge.game.spellability.SpellAbility a1,java.util.Collection<java.lang.String> a2,boolean a3) {
            if(getPlayer()!=local){return super.chooseSomeType(a0,a1,a2,a3);}
            if(fullHumanChoices){
                String kind=a0.equalsIgnoreCase("Creature")?"SubType":null;
                for(String possible:List.of("SubType","CardType","SuperType")){
                    if(kind!=null)break;
                    JsonObject ids=TYPE_ENUM_IDS.getAsJsonObject(possible);boolean matches=ids!=null;
                    for(String option:a2)if(ids==null || !ids.has(option.toLowerCase(Locale.ROOT)))matches=false;
                    if(matches){kind=possible;break;}
                }
                if(kind==null){JsonObject subtypes=TYPE_ENUM_IDS.getAsJsonObject("SubType");throw new UnsupportedOperationException("Offered type list has no complete original Arena enum binding: "+a0+"; unmapped subtypes="+a2.stream().filter(name->subtypes==null || !subtypes.has(name.toLowerCase(Locale.ROOT))).limit(12).toList());}
                JsonObject context=choiceSource(a1);context.addProperty("typeKind",kind);JsonObject ids=TYPE_ENUM_IDS.getAsJsonObject(kind);
                List<String> offered=new ArrayList<>(),unavailable=new ArrayList<>();for(String name:a2)(ids.has(name.toLowerCase(Locale.ROOT))?offered:unavailable).add(name);
                if(!unavailable.isEmpty()){context.add("typesAbsentFromInstalledArena",JSON.toJsonTree(unavailable));researchCallbackAudit.add("Arena type catalogue excludes: "+unavailable);}
                List<String> selected=selectChoice("type",a0,offered,a3?0:1,1,false,label->{JsonObject option=new JsonObject();option.addProperty("label",label);option.add("nativeTypeId",ids.get(label.toLowerCase(Locale.ROOT)));return option;},context);
                return selected.isEmpty()?null:selected.get(0);
            }
            unsupportedDecision="Unmapped human callback: public java.lang.String forge.ai.PlayerControllerAi.chooseSomeType(java.lang.String,forge.game.spellability.SpellAbility,java.util.Collection<java.lang.String>,boolean)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.card.Card> chooseCardsForSplice(forge.game.spellability.SpellAbility a0,java.util.List<forge.game.card.Card> a1) {
            if(getPlayer()!=local){return super.chooseCardsForSplice(a0,a1);}
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.card.Card> forge.ai.PlayerControllerAi.chooseCardsForSplice(forge.game.spellability.SpellAbility,java.util.List<forge.game.card.Card>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.card.Card> chooseContraptionsToCrank(java.util.List<forge.game.card.Card> a0) {
            if(getPlayer()!=local){return super.chooseContraptionsToCrank(a0);}
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.card.Card> forge.ai.PlayerControllerAi.chooseContraptionsToCrank(java.util.List<forge.game.card.Card>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.card.Card> enlistAttackers(java.util.List<forge.game.card.Card> a0) {
            if(getPlayer()!=local){return super.enlistAttackers(a0);}
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.card.Card> forge.ai.PlayerControllerAi.enlistAttackers(java.util.List<forge.game.card.Card>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.card.Card> exertAttackers(java.util.List<forge.game.card.Card> a0) {
            if(getPlayer()!=local){return super.exertAttackers(a0);}
            if(fullHumanChoices){
                // PhaseHandler offers only declared attackers with an optional
                // CostExert. Match the original human 0..N selection contract;
                // Forge owns the cost, trigger, extra phases and skipped untap.
                if(a0.isEmpty())return new ArrayList<>();
                JsonObject context=new JsonObject();context.addProperty("context","exert-attackers");context.addProperty("sourceForgeId",a0.get(0).getId());
                return selectChoice("cards-effect","Choose attackers to exert",new ArrayList<>(a0),0,a0.size(),false,c->{
                    JsonObject option=new JsonObject();option.addProperty("forgeId",c.getId());option.addProperty("entityKind","card");option.addProperty("label",c.getName());option.addProperty("privateToSeat",inputSeat());option.addProperty("identityVisible",true);return option;
                },context);
            }
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.card.Card> forge.ai.PlayerControllerAi.exertAttackers(java.util.List<forge.game.card.Card>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.cost.CostPart> orderCosts(java.util.List<forge.game.cost.CostPart> a0) {
            if(getPlayer()!=local){return super.orderCosts(a0);}
            if(fullHumanChoices)return new ArrayList<>(a0);
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.cost.CostPart> forge.ai.PlayerControllerAi.orderCosts(java.util.List<forge.game.cost.CostPart>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.spellability.OptionalCostValue> chooseOptionalCosts(forge.game.spellability.SpellAbility a0,java.util.List<forge.game.spellability.OptionalCostValue> a1) {
            if(getPlayer()!=local){return super.chooseOptionalCosts(a0,a1);}
            if(fullHumanChoices)return optionChoice("Choose additional costs for "+a0.getHostCard().getName(),a1,0,a1.size(),Object::toString,a0);
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.spellability.OptionalCostValue> forge.ai.PlayerControllerAi.chooseOptionalCosts(forge.game.spellability.SpellAbility,java.util.List<forge.game.spellability.OptionalCostValue>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.spellability.SpellAbility> chooseSaToActivateFromOpeningHand(java.util.List<forge.game.spellability.SpellAbility> a0) {
            if(getPlayer()!=local){return super.chooseSaToActivateFromOpeningHand(a0);}
            if(fullHumanChoices){
                Map<Integer,SpellAbility> byCard=new LinkedHashMap<>();for(var ability:a0)byCard.putIfAbsent(ability.getHostCard().getId(),ability);
                List<SpellAbility> offered=new ArrayList<>(byCard.values());if(offered.isEmpty())return List.of();
                return optionChoice("Choose opening-hand abilities in activation order",offered,0,offered.size(),a->a.getHostCard().getName(),null);
            }
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.spellability.SpellAbility> forge.ai.PlayerControllerAi.chooseSaToActivateFromOpeningHand(java.util.List<forge.game.spellability.SpellAbility>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.game.spellability.SpellAbility> orderSimultaneousSa(java.util.List<forge.game.spellability.SpellAbility> a0) {
            if(getPlayer()!=local){return super.orderSimultaneousSa(a0);}
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.game.spellability.SpellAbility> forge.ai.PlayerControllerAi.orderSimultaneousSa(java.util.List<forge.game.spellability.SpellAbility>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.List<forge.item.PaperCard> chooseCardsYouWonToAddToDeck(java.util.List<forge.item.PaperCard> a0) {
            if(getPlayer()!=local){return super.chooseCardsYouWonToAddToDeck(a0);}
            unsupportedDecision="Unmapped human callback: public java.util.List<forge.item.PaperCard> forge.ai.PlayerControllerAi.chooseCardsYouWonToAddToDeck(java.util.List<forge.item.PaperCard>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public List<DieRollResult> chooseDiceToReroll(List<DieRollResult> rolls,int minimum,int maximum) {
            if(getPlayer()!=local)return super.chooseDiceToReroll(rolls,minimum,maximum);
            if(fullHumanChoices){
                var selected=optionChoice("Choose dice to reroll",rolls,minimum,Math.min(maximum,rolls.size()),ResearchStrictController::dieLabel,null);
                return rolls.stream().filter(r->selected.stream().anyMatch(s->s==r)).collect(java.util.stream.Collectors.toList());
            }
            unsupportedDecision="Unmapped human callback: chooseDiceToReroll";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.Map<forge.game.GameEntity, java.lang.Integer> divideShield(forge.game.card.Card a0,java.util.Map<forge.game.GameEntity, java.lang.Integer> a1,int a2) {
            if(getPlayer()!=local){return super.divideShield(a0,a1,a2);}
            unsupportedDecision="Unmapped human callback: public java.util.Map<forge.game.GameEntity, java.lang.Integer> forge.ai.PlayerControllerAi.divideShield(forge.game.card.Card,java.util.Map<forge.game.GameEntity, java.lang.Integer>,int)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.Map<forge.game.card.Card, forge.card.mana.ManaCostShard> chooseCardsForConvokeOrImprovise(forge.game.spellability.SpellAbility a0,forge.card.mana.ManaCost a1,forge.game.card.CardCollectionView a2,boolean a3,boolean a4,java.lang.Integer a5) {
            if(getPlayer()!=local){return super.chooseCardsForConvokeOrImprovise(a0,a1,a2,a3,a4,a5);}
            if(fullHumanChoices){
                if(actionProbeDepth>0)return super.chooseCardsForConvokeOrImprovise(a0,a1,a2,a3,a4,a5);
                List<Card> offered=new ArrayList<>();for(Card card:a2)offered.add(card);
                int max=a5==null?offered.size():Math.min(offered.size(),a5);
                var chosen=selectChoice("cards-effect","Choose permanents for convoke or improvise",offered,0,max,false,c->{JsonObject o=new JsonObject();o.addProperty("forgeId",c.getId());o.addProperty("entityKind","card");o.addProperty("label",c.getName());o.addProperty("privateToSeat",inputSeat());o.addProperty("identityVisible",true);return o;},choiceSource(a0));
                Map<Card,forge.card.mana.ManaCostShard> result=new LinkedHashMap<>();
                var remainder=new forge.game.mana.ManaCostBeingPaid(a1);
                for(Card card:chosen){
                    List<Integer> colors=new ArrayList<>();
                    for(int color:new int[]{0,1,2,4,8,16}){
                        if(color!=0 && (a3 || (card.getColor().getColor()&color)==0))continue;
                        var candidate=new forge.game.mana.ManaCostBeingPaid(remainder);if(candidate.payManaViaConvoke((byte)color)!=null)colors.add(color);
                    }
                    if(colors.isEmpty())throw new IllegalArgumentException("Selected convoke permanent cannot pay any remaining shard");
                    int color=colors.size()==1?colors.get(0):optionChoice("Choose the cost paid by "+card.getName(),colors,1,1,c->Map.of(0,"Generic",1,"White",2,"Blue",4,"Black",8,"Red",16,"Green").get(c),a0).get(0);
                    result.put(card,remainder.payManaViaConvoke((byte)color));
                }
                return result;
            }
            unsupportedDecision="Convoke, improvise or waterbend payment selection is not connected for "+a0.getHostCard().getName();throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public java.util.Map<java.lang.Byte, java.lang.Integer> specifyManaCombo(forge.game.spellability.SpellAbility a0,forge.card.ColorSet a1,int a2,boolean a3) {
            if(getPlayer()!=local){return super.specifyManaCombo(a0,a1,a2,a3);}
            if(fullHumanChoices){
                List<forge.card.MagicColor.Color> available=new ArrayList<>();for(var color:a1.getOrderedColors())if(color!=forge.card.MagicColor.Color.COLORLESS)available.add(color);
                if(a2<0 || a2>0 && available.isEmpty() || a3 && a2>available.size())throw new UnsupportedOperationException("Original mana distribution has unsatisfiable bounds");
                Map<Byte,Integer> result=new LinkedHashMap<>();int remaining=a2;
                while(remaining>0){
                    var color=available.size()==1?available.get(0):chooseColors("Choose a color of mana for "+a0.getHostCard().getName(),a0,1,1,forge.card.ColorSet.fromEnums(available)).iterator().next();
                    int count=a3?1:available.size()==1?remaining:numberChoice(a0,"How much "+color.name().toLowerCase()+" mana?",1,remaining);
                    result.put(color.getColorMask(),count);remaining-=count;available.remove(color);
                }
                return result;
            }
            unsupportedDecision="Unmapped human callback: public java.util.Map<java.lang.Byte, java.lang.Integer> forge.ai.PlayerControllerAi.specifyManaCombo(forge.game.spellability.SpellAbility,forge.card.ColorSet,int,boolean)";throw new UnsupportedOperationException(unsupportedDecision);
        }
        @Override public org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject> chooseTarget(forge.game.spellability.SpellAbility a0,java.util.List<org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject>> a1) {
            if(getPlayer()!=local){return super.chooseTarget(a0,a1);}
            unsupportedDecision="Unmapped human callback: public org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject> forge.ai.PlayerControllerAi.chooseTarget(forge.game.spellability.SpellAbility,java.util.List<org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject>>)";throw new UnsupportedOperationException(unsupportedDecision);
        }
    } // 84 inherited callbacks rejected for human research cases

    static class MultiplayerController extends ResearchStrictController {
        MultiplayerController(Game g,Player p,LobbyPlayer l){super(g,p,l);}
        @Override public <T extends forge.game.GameEntity> T chooseSingleEntityForEffect(forge.util.collect.FCollectionView<T> p0,forge.game.player.DelayedReveal p1,forge.game.spellability.SpellAbility p2,java.lang.String p3,boolean p4,forge.game.player.Player p5,java.util.Map<java.lang.String, java.lang.Object> p6){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleEntityForEffect(p0,p1,p2,p3,p4,p5,p6);}}
        @Override public <T extends forge.game.GameEntity> java.util.List<T> chooseEntitiesForEffect(forge.util.collect.FCollectionView<T> p0,int p1,int p2,forge.game.player.DelayedReveal p3,forge.game.spellability.SpellAbility p4,java.lang.String p5,forge.game.player.Player p6,java.util.Map<java.lang.String, java.lang.Object> p7){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseEntitiesForEffect(p0,p1,p2,p3,p4,p5,p6,p7);}}
        @Override public boolean chooseBinary(forge.game.spellability.SpellAbility p0,java.lang.String p1,forge.game.player.PlayerController.BinaryChoiceType p2,java.lang.Boolean p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseBinary(p0,p1,p2,p3);}}
        @Override public boolean chooseBinary(forge.game.spellability.SpellAbility p0,java.lang.String p1,forge.game.player.PlayerController.BinaryChoiceType p2,java.util.Map<java.lang.String, java.lang.Object> p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseBinary(p0,p1,p2,p3);}}
        @Override public boolean confirmAction(forge.game.spellability.SpellAbility p0,forge.game.player.PlayerActionConfirmMode p1,java.lang.String p2,java.util.List<java.lang.String> p3,forge.game.card.Card p4,java.util.Map<java.lang.String, java.lang.Object> p5){try(HumanContext ignored=new HumanContext(getPlayer())){return super.confirmAction(p0,p1,p2,p3,p4,p5);}}
        @Override public boolean playTrigger(forge.game.card.Card p0,forge.game.trigger.WrappedAbility p1,boolean p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.playTrigger(p0,p1,p2);}}
        @Override public boolean confirmReplacementEffect(forge.game.replacement.ReplacementEffect p0,forge.game.spellability.SpellAbility p1,forge.game.GameEntity p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.confirmReplacementEffect(p0,p1,p2,p3);}}
        @Override public boolean isAI(){try(HumanContext ignored=new HumanContext(getPlayer())){return super.isAI();}}
        @Override public boolean mulliganKeepHand(forge.game.player.Player p0,int p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.mulliganKeepHand(p0,p1);}}
        @Override public boolean payManaCost(forge.card.mana.ManaCost p0,forge.game.cost.CostPartMana p1,forge.game.spellability.SpellAbility p2,java.lang.String p3,forge.game.mana.ManaConversionMatrix p4,boolean p5){try(HumanContext ignored=new HumanContext(getPlayer())){return super.payManaCost(p0,p1,p2,p3,p4,p5);}}
        @Override public boolean playChosenSpellAbility(forge.game.spellability.SpellAbility p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.playChosenSpellAbility(p0);}}
        @Override public boolean applyManaToCost(forge.game.mana.ManaCostBeingPaid p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,forge.game.mana.ManaConversionMatrix p3,boolean p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.applyManaToCost(p0,p1,p2,p3,p4);}}
        @Override public boolean chooseCardsPile(forge.game.spellability.SpellAbility p0,forge.game.card.CardCollectionView p1,forge.game.card.CardCollectionView p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsPile(p0,p1,p2,p3);}}
        @Override public boolean chooseFlipResult(forge.game.spellability.SpellAbility p0,forge.game.player.Player p1,boolean p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseFlipResult(p0,p1,p2);}}
        @Override public boolean chooseTargetsFor(forge.game.spellability.SpellAbility p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseTargetsFor(p0);}}
        @Override public boolean confirmBidAction(forge.game.spellability.SpellAbility p0,forge.game.player.PlayerActionConfirmMode p1,java.lang.String p2,int p3,forge.game.player.Player p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.confirmBidAction(p0,p1,p2,p3,p4);}}
        @Override public boolean confirmPayment(forge.game.cost.CostPart p0,java.lang.String p1,forge.game.spellability.SpellAbility p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.confirmPayment(p0,p1,p2);}}
        @Override public boolean confirmStaticApplication(forge.game.card.Card p0,forge.game.player.PlayerActionConfirmMode p1,java.lang.String p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.confirmStaticApplication(p0,p1,p2,p3);}}
        @Override public boolean confirmTrigger(forge.game.trigger.WrappedAbility p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.confirmTrigger(p0);}}
        @Override public boolean payCombatCost(forge.game.card.Card p0,forge.game.cost.Cost p1,forge.game.spellability.SpellAbility p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.payCombatCost(p0,p1,p2,p3);}}
        @Override public boolean payCostDuringRoll(forge.game.cost.Cost p0,forge.game.spellability.SpellAbility p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.payCostDuringRoll(p0,p1);}}
        @Override public boolean payCostToPreventEffect(forge.game.cost.Cost p0,forge.game.spellability.SpellAbility p1,boolean p2,forge.util.collect.FCollectionView<forge.game.player.Player> p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.payCostToPreventEffect(p0,p1,p2,p3);}}
        @Override public boolean playSaFromPlayEffect(forge.game.spellability.SpellAbility p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.playSaFromPlayEffect(p0);}}
        @Override public boolean willPutCardOnTop(forge.game.card.Card p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.willPutCardOnTop(p0);}}
        @Override public byte chooseColor(java.lang.String p0,forge.game.spellability.SpellAbility p1,forge.card.ColorSet p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseColor(p0,p1,p2);}}
        @Override public byte chooseColorAllowColorless(java.lang.String p0,forge.game.card.Card p1,forge.card.ColorSet p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseColorAllowColorless(p0,p1,p2);}}
        @Override public forge.card.ColorSet chooseColors(java.lang.String p0,forge.game.spellability.SpellAbility p1,int p2,int p3,forge.card.ColorSet p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseColors(p0,p1,p2,p3,p4);}}
        @Override public forge.card.ICardFace chooseSingleCardFace(forge.game.spellability.SpellAbility p0,java.lang.String p1,java.util.function.Predicate<forge.card.ICardFace> p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleCardFace(p0,p1,p2,p3);}}
        @Override public forge.card.ICardFace chooseSingleCardFace(forge.game.spellability.SpellAbility p0,java.util.List<forge.card.ICardFace> p1,java.lang.String p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleCardFace(p0,p1,p2);}}
        @Override public forge.game.PlanarDice choosePDRollToIgnore(java.util.List<forge.game.PlanarDice> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.choosePDRollToIgnore(p0);}}
        @Override public forge.game.ability.effects.RollDiceEffect.DieRollResult chooseRollToSwap(java.util.List<forge.game.ability.effects.RollDiceEffect.DieRollResult> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseRollToSwap(p0);}}
        @Override public forge.game.card.Card chooseSingleCardForZoneChange(forge.game.zone.ZoneType p0,java.util.List<forge.game.zone.ZoneType> p1,forge.game.spellability.SpellAbility p2,forge.game.card.CardCollection p3,forge.game.player.DelayedReveal p4,java.lang.String p5,boolean p6,forge.game.player.Player p7){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleCardForZoneChange(p0,p1,p2,p3,p4,p5,p6,p7);}}
        @Override public forge.game.card.Card chooseCardToKeepStickers(forge.game.card.CardCollectionView p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardToKeepStickers(p0);}}
        @Override public forge.game.card.CardCollection chooseCardsToDiscardFrom(forge.game.player.Player p0,forge.game.spellability.SpellAbility p1,forge.game.card.CardCollection p2,int p3,int p4,DelayedReveal p5){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsToDiscardFrom(p0,p1,p2,p3,p4,p5);}}
        @Override public forge.game.card.CardCollection chooseCardsForEffectMultiple(java.util.Map<java.lang.String, forge.game.card.CardCollection> p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,boolean p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsForEffectMultiple(p0,p1,p2,p3);}}
        @Override public forge.game.card.CardCollection orderAttackers(forge.game.card.Card p0,forge.game.card.CardCollection p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.orderAttackers(p0,p1);}}
        @Override public forge.game.card.CardCollection orderBlocker(forge.game.card.Card p0,forge.game.card.Card p1,forge.game.card.CardCollection p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.orderBlocker(p0,p1,p2);}}
        @Override public forge.game.card.CardCollection orderBlockers(forge.game.card.Card p0,forge.game.card.CardCollection p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.orderBlockers(p0,p1);}}
        @Override public forge.game.card.CardCollectionView chooseCardsForEffect(forge.game.card.CardCollectionView p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,int p3,int p4,boolean p5,java.util.Map<java.lang.String, java.lang.Object> p6){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsForEffect(p0,p1,p2,p3,p4,p5,p6);}}
        @Override public forge.game.card.CardCollectionView chooseCardsToDiscardFrom(forge.game.player.Player p0,forge.game.spellability.SpellAbility p1,forge.game.card.CardCollection p2,int p3,int p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsToDiscardFrom(p0,p1,p2,p3,p4);}}
        @Override public forge.game.card.CardCollectionView choosePermanentsToSacrifice(forge.game.spellability.SpellAbility p0,int p1,int p2,forge.game.card.CardCollectionView p3,java.lang.String p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.choosePermanentsToSacrifice(p0,p1,p2,p3,p4);}}
        @Override public forge.game.card.CardCollectionView orderMoveToZoneList(forge.game.card.CardCollectionView p0,forge.game.zone.ZoneType p1,forge.game.spellability.SpellAbility p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.orderMoveToZoneList(p0,p1,p2);}}
        @Override public forge.game.card.CardCollectionView cheatShuffle(forge.game.card.CardCollectionView p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.cheatShuffle(p0);}}
        @Override public forge.game.card.CardCollectionView chooseCardsToDiscardToMaximumHandSize(int p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsToDiscardToMaximumHandSize(p0);}}
        @Override public forge.game.card.CardCollectionView tuckCardsViaMulligan(forge.game.card.CardCollectionView p0,int p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.tuckCardsViaMulligan(p0,p1);}}
        @Override public forge.game.card.CardCollectionView chooseCardsForCost(forge.game.card.CardCollectionView p0,forge.game.spellability.SpellAbility p1,forge.game.cost.CostPartWithList p2,int p3,boolean p4,java.lang.String p5){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsForCost(p0,p1,p2,p3,p4,p5);}}
        @Override public forge.game.card.CardCollectionView chooseCardsToDelve(int p0,forge.game.card.CardCollection p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsToDelve(p0,p1);}}
        @Override public forge.game.card.CardCollectionView chooseCardsToDiscardUnlessType(int p0,forge.game.card.CardCollectionView p1,java.lang.String[] p2,forge.game.spellability.SpellAbility p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsToDiscardUnlessType(p0,p1,p2,p3);}}
        @Override public forge.game.card.CardCollectionView chooseCardsToRevealFromHand(int p0,int p1,forge.game.card.CardCollectionView p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsToRevealFromHand(p0,p1,p2);}}
        @Override public forge.game.card.CardCollectionView choosePermanentsToDestroy(forge.game.spellability.SpellAbility p0,int p1,int p2,forge.game.card.CardCollectionView p3,java.lang.String p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.choosePermanentsToDestroy(p0,p1,p2,p3,p4);}}
        @Override public forge.game.card.CardState chooseSingleCardState(forge.game.spellability.SpellAbility p0,java.util.List<forge.game.card.CardState> p1,java.lang.String p2,java.util.Map<java.lang.String, java.lang.Object> p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleCardState(p0,p1,p2,p3);}}
        @Override public forge.game.card.CounterType chooseCounterType(java.util.List<forge.game.card.CounterType> p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,java.util.Map<java.lang.String, java.lang.Object> p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCounterType(p0,p1,p2,p3);}}
        @Override public forge.game.card.sticker.Sticker chooseSticker(java.util.List<forge.game.card.sticker.Sticker> p0,forge.game.card.Card p1,forge.game.spellability.SpellAbility p2,boolean p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSticker(p0,p1,p2,p3);}}
        @Override public forge.game.cost.CostDecisionMakerBase getCostDecisionMaker(forge.game.player.Player p0,forge.game.spellability.SpellAbility p1,boolean p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.getCostDecisionMaker(p0,p1,p2,p3);}}
        @Override public forge.game.mana.Mana chooseManaFromPool(java.util.List<forge.game.mana.Mana> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseManaFromPool(p0);}}
        @Override public forge.game.player.Player chooseStartingPlayer(boolean p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseStartingPlayer(p0);}}
        @Override public forge.game.player.Player choosePlayerToAssistPayment(forge.util.collect.FCollectionView<forge.game.player.Player> p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,int p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.choosePlayerToAssistPayment(p0,p1,p2,p3);}}
        @Override public forge.game.replacement.ReplacementEffect chooseSingleReplacementEffect(java.util.List<forge.game.replacement.ReplacementEffect> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleReplacementEffect(p0);}}
        @Override public forge.game.spellability.SpellAbility getAbilityToPlay(forge.game.card.Card p0,java.util.List<forge.game.spellability.SpellAbility> p1,forge.util.ITriggerEvent p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.getAbilityToPlay(p0,p1,p2);}}
        @Override public forge.game.spellability.SpellAbility chooseSingleSpellForEffect(java.util.List<forge.game.spellability.SpellAbility> p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,java.util.Map<java.lang.String, java.lang.Object> p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleSpellForEffect(p0,p1,p2,p3);}}
        @Override public forge.game.spellability.TargetChoices chooseNewTargetsFor(forge.game.spellability.SpellAbility p0,java.util.function.Predicate<forge.game.GameObject> p1,boolean p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseNewTargetsFor(p0,p1,p2);}}
        @Override public forge.game.staticability.StaticAbility chooseSingleStaticAbility(java.util.List<forge.game.staticability.StaticAbility> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSingleStaticAbility(p0);}}
        @Override public forge.game.zone.PlayerZone chooseStartingHand(java.util.List<forge.game.zone.PlayerZone> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseStartingHand(p0);}}
        @Override public int chooseNumber(forge.game.spellability.SpellAbility p0,java.lang.String p1,int p2,int p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseNumber(p0,p1,p2,p3);}}
        @Override public int chooseNumber(forge.game.spellability.SpellAbility p0,java.lang.String p1,int p2,int p3,java.util.Map<java.lang.String, java.lang.Object> p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseNumber(p0,p1,p2,p3,p4);}}
        @Override public int chooseNumber(forge.game.spellability.SpellAbility p0,java.lang.String p1,java.util.List<java.lang.Integer> p2,forge.game.player.Player p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseNumber(p0,p1,p2,p3);}}
        @Override public int chooseNumberForCostReduction(forge.game.spellability.SpellAbility p0,int p1,int p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseNumberForCostReduction(p0,p1,p2);}}
        @Override public int chooseNumberForKeywordCost(forge.game.spellability.SpellAbility p0,forge.game.cost.Cost p1,forge.game.keyword.KeywordInterface p2,java.lang.String p3,int p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseNumberForKeywordCost(p0,p1,p2,p3,p4);}}
        @Override public int chooseSprocket(forge.game.card.Card p0,java.util.List<java.lang.Integer> p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSprocket(p0,p1);}}
        @Override public int chooseStickerNamePosition(forge.game.card.sticker.Sticker p0,forge.game.card.Card p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseStickerNamePosition(p0,p1);}}
        @Override public java.lang.Integer announceRequirements(forge.game.spellability.SpellAbility p0,int p1,int p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.announceRequirements(p0,p1,p2,p3);}}
        @Override public java.lang.Integer chooseRollToIgnore(java.util.List<java.lang.Integer> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseRollToIgnore(p0);}}
        @Override public DieRollResult chooseRollToModify(List<DieRollResult> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseRollToModify(p0);}}
        @Override public StaticAbility chooseAbilityToModifyWith(List<StaticAbility> p0,String p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseAbilityToModifyWith(p0,p1);}}
        @Override public java.lang.Object vote(forge.game.spellability.SpellAbility p0,java.lang.String p1,java.util.List<java.lang.Object> p2,com.google.common.collect.ListMultimap<java.lang.Object, forge.game.player.Player> p3,forge.game.player.Player p4,boolean p5){try(HumanContext ignored=new HumanContext(getPlayer())){return super.vote(p0,p1,p2,p3,p4,p5);}}
        @Override public java.lang.String chooseProtectionType(forge.game.spellability.SpellAbility p0,java.util.List<java.lang.String> p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseProtectionType(p0,p1);}}
        @Override public java.lang.String chooseCardName(forge.game.spellability.SpellAbility p0,java.util.List<forge.card.ICardFace> p1,java.lang.String p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardName(p0,p1,p2);}}
        @Override public java.lang.String chooseCardName(forge.game.spellability.SpellAbility p0,java.util.function.Predicate<forge.card.ICardFace> p1,java.lang.String p2,java.lang.String p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardName(p0,p1,p2,p3);}}
        @Override public java.lang.String chooseKeywordForPump(java.util.List<java.lang.String> p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,forge.game.card.Card p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseKeywordForPump(p0,p1,p2,p3);}}
        @Override public java.lang.String chooseRollSwapValue(java.util.List<java.lang.String> p0,java.lang.Integer p1,int p2,int p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseRollSwapValue(p0,p1,p2,p3);}}
        @Override public java.lang.String chooseSector(forge.game.card.Card p0,java.lang.String p1,java.util.List<java.lang.String> p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSector(p0,p1,p2);}}
        @Override public java.lang.String chooseSomeType(java.lang.String p0,forge.game.spellability.SpellAbility p1,java.util.Collection<java.lang.String> p2,boolean p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSomeType(p0,p1,p2,p3);}}
        @Override public java.util.List<forge.game.card.Card> chooseCardsForZoneChange(forge.game.zone.ZoneType p0,java.util.List<forge.game.zone.ZoneType> p1,forge.game.spellability.SpellAbility p2,forge.game.card.CardCollection p3,int p4,int p5,forge.game.player.DelayedReveal p6,java.lang.String p7,forge.game.player.Player p8){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsForZoneChange(p0,p1,p2,p3,p4,p5,p6,p7,p8);}}
        @Override public java.util.List<forge.game.card.Card> chooseCardsForSplice(forge.game.spellability.SpellAbility p0,java.util.List<forge.game.card.Card> p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsForSplice(p0,p1);}}
        @Override public java.util.List<forge.game.card.Card> chooseContraptionsToCrank(java.util.List<forge.game.card.Card> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseContraptionsToCrank(p0);}}
        @Override public java.util.List<forge.game.card.Card> enlistAttackers(java.util.List<forge.game.card.Card> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.enlistAttackers(p0);}}
        @Override public java.util.List<forge.game.card.Card> exertAttackers(java.util.List<forge.game.card.Card> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.exertAttackers(p0);}}
        @Override public java.util.List<forge.game.cost.CostPart> orderCosts(java.util.List<forge.game.cost.CostPart> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.orderCosts(p0);}}
        @Override public java.util.List<forge.game.spellability.AbilitySub> chooseModeForAbility(forge.game.spellability.SpellAbility p0,java.util.List<forge.game.spellability.AbilitySub> p1,int p2,int p3,boolean p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseModeForAbility(p0,p1,p2,p3,p4);}}
        @Override public java.util.List<forge.game.spellability.OptionalCostValue> chooseOptionalCosts(forge.game.spellability.SpellAbility p0,java.util.List<forge.game.spellability.OptionalCostValue> p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseOptionalCosts(p0,p1);}}
        @Override public java.util.List<forge.game.spellability.SpellAbility> chooseSpellAbilitiesForEffect(java.util.List<forge.game.spellability.SpellAbility> p0,forge.game.spellability.SpellAbility p1,java.lang.String p2,int p3,java.util.Map<java.lang.String, java.lang.Object> p4){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSpellAbilitiesForEffect(p0,p1,p2,p3,p4);}}
        @Override public java.util.List<forge.game.spellability.SpellAbility> chooseSpellAbilityToPlay(){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSpellAbilityToPlay();}}
        @Override public java.util.List<forge.game.spellability.SpellAbility> chooseSaToActivateFromOpeningHand(java.util.List<forge.game.spellability.SpellAbility> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseSaToActivateFromOpeningHand(p0);}}
        @Override public java.util.List<forge.game.spellability.SpellAbility> orderSimultaneousSa(java.util.List<forge.game.spellability.SpellAbility> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.orderSimultaneousSa(p0);}}
        @Override public java.util.List<forge.item.PaperCard> chooseCardsYouWonToAddToDeck(java.util.List<forge.item.PaperCard> p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsYouWonToAddToDeck(p0);}}
        @Override public List<DieRollResult> chooseDiceToReroll(List<DieRollResult> p0,int p1,int p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseDiceToReroll(p0,p1,p2);}}
        @Override public java.util.Map<forge.game.GameEntity, java.lang.Integer> divideShield(forge.game.card.Card p0,java.util.Map<forge.game.GameEntity, java.lang.Integer> p1,int p2){try(HumanContext ignored=new HumanContext(getPlayer())){return super.divideShield(p0,p1,p2);}}
        @Override public java.util.Map<forge.game.card.Card, forge.card.mana.ManaCostShard> chooseCardsForConvokeOrImprovise(forge.game.spellability.SpellAbility p0,forge.card.mana.ManaCost p1,forge.game.card.CardCollectionView p2,boolean p3,boolean p4,java.lang.Integer p5){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseCardsForConvokeOrImprovise(p0,p1,p2,p3,p4,p5);}}
        @Override public java.util.Map<forge.game.card.Card, java.lang.Integer> assignCombatDamage(forge.game.card.Card p0,forge.game.card.CardCollectionView p1,forge.game.card.CardCollectionView p2,int p3,forge.game.GameEntity p4,boolean p5){try(HumanContext ignored=new HumanContext(getPlayer())){return super.assignCombatDamage(p0,p1,p2,p3,p4,p5);}}
        @Override public java.util.Map<java.lang.Byte, java.lang.Integer> specifyManaCombo(forge.game.spellability.SpellAbility p0,forge.card.ColorSet p1,int p2,boolean p3){try(HumanContext ignored=new HumanContext(getPlayer())){return super.specifyManaCombo(p0,p1,p2,p3);}}
        @Override public org.apache.commons.lang3.tuple.ImmutablePair<forge.game.card.CardCollection, forge.game.card.CardCollection> arrangeForScry(forge.game.card.CardCollection p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.arrangeForScry(p0);}}
        @Override public org.apache.commons.lang3.tuple.ImmutablePair<forge.game.card.CardCollection, forge.game.card.CardCollection> arrangeForSurveil(forge.game.card.CardCollection p0){try(HumanContext ignored=new HumanContext(getPlayer())){return super.arrangeForSurveil(p0);}}
        @Override public org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject> chooseTarget(forge.game.spellability.SpellAbility p0,java.util.List<org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject>> p1){try(HumanContext ignored=new HumanContext(getPlayer())){return super.chooseTarget(p0,p1);}}
        @Override public void orderAndPlaySimultaneousSa(java.util.List<forge.game.spellability.SpellAbility> p0){try(HumanContext ignored=new HumanContext(getPlayer())){super.orderAndPlaySimultaneousSa(p0);}}
        @Override public void reveal(forge.game.card.CardCollectionView p0,forge.game.zone.ZoneType p1,forge.game.player.Player p2,java.lang.String p3,boolean p4){try(HumanContext ignored=new HumanContext(getPlayer())){super.reveal(p0,p1,p2,p3,p4);}}
        @Override public void reveal(java.util.List<forge.game.card.CardView> p0,forge.game.zone.ZoneType p1,forge.game.player.PlayerView p2,java.lang.String p3,boolean p4){try(HumanContext ignored=new HumanContext(getPlayer())){super.reveal(p0,p1,p2,p3,p4);}}
        @Override public void declareAttackers(forge.game.player.Player p0,forge.game.combat.Combat p1){try(HumanContext ignored=new HumanContext(getPlayer())){super.declareAttackers(p0,p1);}}
        @Override public void declareBlockers(forge.game.player.Player p0,forge.game.combat.Combat p1){try(HumanContext ignored=new HumanContext(getPlayer())){super.declareBlockers(p0,p1);}}
    }

    static class LocalSeat extends LobbyPlayerAi {
        final boolean humanSeat;
        LocalSeat(String name,boolean humanSeat){super(name,Collections.emptySet());this.humanSeat=humanSeat;setAiProfile("Default");}
        @Override public Player createIngamePlayer(Game g,int id){Player p=new Player(getName(),g,id);p.setFirstController(multiplayer?new MultiplayerController(g,p,this):researchAdmission && humanSeat?new ResearchStrictController(g,p,this):new PassiveController(g,p,this));return p;}
    }
    static String presentationKey(Card c){
        if(horde!=null && horde.physicalToken(c))return HordeRules.TOKEN;
        if(fullHumanChoices && c.isEmblem() && c.getEffectSourceAbility()!=null){
            var creator=c.getEffectSourceAbility();
            // A borrowed ability still creates its original emblem. Nicol
            // Bolas gaining Chandra's +2 does not create a Nicol Bolas emblem.
            Card original=creator.getOriginalHost();
            return "emblem:"+(original==null?creator.getHostCard():original).getName();
        }
        if(fullHumanChoices && c.isImmutable() && !c.isEmblem()){
            Set<Integer> seen=new HashSet<>();
            while(c.isImmutable() && !c.isEmblem()){
                if(!seen.add(c.getId()) || seen.size()>16)throw new UnsupportedOperationException("Cyclic effect presentation source");
                Card parent=c.getEffectSource();if(parent==null && c.getEffectSourceAbility()!=null)parent=c.getEffectSourceAbility().getHostCard();
                if(parent==null)break;c=parent;
            }
        }
        if(fullHumanChoices){
            // A nontoken permanent can become a copy of a token. Conversely,
            // a token can copy a printed card: use the active copiable face.
            String image=c.getCurrentState().getImageKey();
            if((image==null || image.isEmpty()) && c.getPaperCard()!=null)image=c.getPaperCard().getImageKey(false);
            if(image==null)image="";
            if(image.startsWith("t:"))return "token:"+image.substring(2).split("\\|",2)[0]+(c.getCurrentStateName()==forge.card.CardStateName.Backside?":Backside":"");
        }
        return c.getName();
    }
    static Map<String,Object> card(Card c) {
        return card(c,null);
    }
    static Map<String,Object> card(Card c,String pendingZone) {
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("forgeId",c.getId());result.put("arenaId",1000+c.getId());result.put("name",c.getName());result.put("zone",pendingZone==null?c.getZone().getZoneType().name():pendingZone);
        result.put("owner",seat(c.getOwner()));result.put("controller",seat(c.getController()));result.put("tapped",c.isTapped());
        result.put("power",c.getNetPower());result.put("toughness",c.getNetToughness());result.put("sick",c.isSick());result.put("damage",c.getDamage());
        result.put("token",c.isToken() || fullHumanChoices && c.isInZone(ZoneType.Command) && visibleMonarch(c));result.put("colorMask",(int)c.getColor().getColor());result.put("phasedOut",c.isPhasedOut());
        if(fullHumanChoices && c.isCopiedSpell())result.put("ephemeralCopy",true);
        if(fullHumanChoices && c.isEmblem())result.put("objectKind","emblem");
        if(!presentationKey(c).equals(c.getName()))result.put("presentationKey",presentationKey(c));
        if(fullHumanChoices){result.put("namedCards",c.getNamedCards());List<Integer> titles=new ArrayList<>();for(String name:c.getNamedCards()){Integer title=CARD_NAME_IDS.get(name);if(title==null)throw new UnsupportedOperationException("Named card has no original Arena title identity: "+name);titles.add(title);}result.put("namedCardTitleIds",titles);}
        if(fullHumanChoices){Set<Integer> abilities=new LinkedHashSet<>();for(SpellAbility a:c.getSpellAbilities())if(a.isActivatedAbility()){int id=nativeAbility(a,false);if(id!=0)abilities.add(id);}result.put("currentAbilityIds",abilities);}
        if(researchAdmission){result.put("currentTypes",c.getType().getCoreTypes().stream().map(Object::toString).toList());result.put("currentSupertypes",c.getType().getSupertypes().stream().map(Object::toString).toList());result.put("currentSubtypes",new ArrayList<>(c.getType().getSubtypes()));}
        result.put("counters",counters(c));result.put("loyalty",c.getCurrentLoyalty());result.put("defense",c.getCurrentDefense());
        if(c.isPlaneswalker())result.put("baseLoyalty",c.getBaseLoyalty());
        if(c.isBattle()){result.put("baseDefense",c.getCurrentState().getBaseDefense());result.put("protectorSeat",seat(c.getProtectingPlayer()));}
        if(c.isClassCard())result.put("classLevel",c.getClassLevel());
        keywordPresentation(c,result);
        if(horde!=null)horde.presentation(c,result);
        if(researchAdmission)result.put("rulesKeywords",c.getKeywords().stream().map(k->k.getOriginal()).toList());
        List<String> chosenColors=new ArrayList<>();if(c.hasChosenColor())for(String color:c.getChosenColors())chosenColors.add(color);result.put("chosenColors",chosenColors);
        GameEntity attachment=c.getEntityAttachedTo();
        // Forge may attach a resolving Aura before its as-enters choice, while
        // it still occupies the stack. That provisional relationship is not a
        // battlefield attachment in the native client's state model.
        String attachmentPrefix=c.isInZone(ZoneType.Battlefield)?"attachedTo":
            c.isInZone(ZoneType.Stack) && c.isAura() && game.getStack().isResolving()?"provisionalAttachmentTo":null;
        if(attachment!=null && attachmentPrefix==null)throw new UnsupportedOperationException("Attachment outside battlefield or resolving Aura");
        if(attachment instanceof Card target)result.put(attachmentPrefix+"ForgeId",target.getId());
        else if(attachment instanceof Player target)result.put(attachmentPrefix+"Seat",seat(target));
        else if(attachment!=null)throw new UnsupportedOperationException("Unknown live attachment endpoint");
        result.put("commander",c.isRealCommander());
        if(c.isRealCommander())result.put("commandCasts",c.getOwner().getCommanderCast(c));
        if(c.isRealCommander())result.put("commanderTax",c.isInZone(ZoneType.Command)?2*c.getOwner().getCommanderCast(c):0);
        if(c.isToken() && c.getTokenSpawningAbility()!=null)result.put("sourceForgeId",c.getTokenSpawningAbility().getHostCard().getId());
        List<Integer> currentTargets=new ArrayList<>(spellTargets.getOrDefault(c.getId(),List.of()));
        if(c.isInZone(ZoneType.Stack))for(var entry:game.getStack())if(entry.isSpell() && entry.getSourceCard().getId()==c.getId()){
            currentTargets.clear();for(Card target:entry.getTargetChoices().getTargetCards())currentTargets.add(target.getId());
            for(SpellAbility target:entry.getTargetChoices().getTargetSpells())currentTargets.add(target.getHostCard().getId());break;
        }
        result.put("targetForgeIds",currentTargets);
        Combat combat=game.getPhaseHandler().getCombat();
        result.put("blocked",combat!=null && combat.isBlocked(c));
        GameEntity attacked=combat!=null && combat.isAttacking(c)?combat.getDefenderByAttacker(c):null;
        // Combat.removeFromCombat replaces a departed planeswalker/battle
        // defender with Forge's synthetic Card(-1), named <Nothing>. It is
        // not a card identity and must not become a native attack recipient.
        // The attacker remains in Forge combat; no damage is redirected to
        // that permanent's controller when its presentation link is retired.
        boolean retiredDefender=attacked instanceof Card target && target.getId()==-1 && target.getName().equals("<Nothing>");
        result.put("attackDefenderRemoved",retiredDefender);
        if(retiredDefender)attacked=null;
        result.put("attackTarget",attacked instanceof Player?(seat((Player)attacked)):0);
        result.put("attackTargetForgeId",attacked instanceof Card?((Card)attacked).getId():0);
        List<Integer> blocking=new ArrayList<>();if(combat!=null)for(Card a:combat.getAttackersBlockedBy(c))blocking.add(a.getId());result.put("blocking",blocking);
        return result;
    }
    static LandAbility ability(Card c) {
        LandAbility a = new LandAbility(c,c.getCurrentState());a.setActivatingPlayer(local);return a;
    }
    static List<SpellAbility> humanLandOptions(Card c){
        List<SpellAbility> choices=new ArrayList<>();
        for(var a:c.getAllPossibleAbilities(local,false))if(a.isLandAbility() && a.canPlay())choices.add(a);
        return choices;
    }
    static List<Card> humanActionCards(){
        List<Card> cards=new ArrayList<>();
        for(Card c:game.getCardsInGame()){
            // As-enters replacement choices can expose a copy before it has a zone.
            if(c.getZone()==null)continue;
            ZoneType z=c.getZone().getZoneType();
            if(Set.of(ZoneType.Hand,ZoneType.Command,ZoneType.Graveyard,ZoneType.Exile).contains(z) || z==ZoneType.Library && c.mayPlayerLook(local))cards.add(c);
        }
        return cards;
    }
    static SpellAbility chooseHumanLandAbility(Card c){
        List<SpellAbility> choices=humanLandOptions(c);if(choices.isEmpty())return null;
        return choices.size()==1?choices.get(0):optionChoice("Choose which land face to play",choices,1,1,a->a.getCardState().getName(),null).get(0);
    }
    static boolean playHumanLand(SpellAbility a){if(!a.canPlay())return false;a.resolve();return true;}
    // The Monarch is Forge's public command-zone rules object. Keep its own
    // source identity for the end-step draw and combat-damage triggers. Other
    // internal game effects must never become visible or playable cards.
    static boolean visibleMonarch(Card c) {
        return c.getGamePieceType()==forge.card.GamePieceType.EFFECT && "The Monarch".equals(c.getName())
            && MAPPED_OBJECTS.contains("token:monarch") && "token:monarch".equals(presentationKey(c));
    }
    static List<Object> zone(ZoneType type) {
        List<Object> result=new ArrayList<>();for(Card c:(type==ZoneType.Battlefield?game.getCardsIncludePhasingIn(type):(type==ZoneType.Stack || type==ZoneType.Graveyard || type==ZoneType.Command || type==ZoneType.Exile)?game.getCardsIn(type):local.getCardsIn(type))){
            if(fullHumanChoices && type==ZoneType.Exile && c.isFaceDown() && !c.mayPlayerLook(local))continue;
            if(type==ZoneType.Command?c.isRealCommander() || fullHumanChoices && (c.isEmblem() || visibleMonarch(c)):type!=ZoneType.Exile || c.isRealCommander() || c.isToken() || ADMITTED_CARDS.contains(c.getName()) || fullHumanChoices && MAPPED_OBJECTS.contains(presentationKey(c)))result.add(card(c));
        }return result;
    }
    static SpellAbility manaAbility(Card c) {
        if (!MANA_COLORS.containsKey(c.getName()) || !c.isInZone(ZoneType.Battlefield) || c.getController()!=local) return null;
        if(c.getManaAbilities().size()!=1)throw new UnsupportedOperationException("Multiple mana abilities require an explicit native choice");
        for (SpellAbility a:c.getManaAbilities()) {a.setActivatingPlayer(local);if(a.canPlay())return a;}
        return null;
    }
    static SpellAbility humanManaAbility(Card card,int nativeId){
        if(!fullHumanChoices)return manaAbility(card);
        if(!card.isInZone(ZoneType.Battlefield) || card.getController()!=local)return null;
        for(SpellAbility a:card.getManaAbilities())if(nativeAbility(a,false)==nativeId){
            a.setActivatingPlayer(local);
            if(a.canPlay() && canPayHumanCosts(a))return a;
        }
        return null;
    }
    static boolean canPayHumanCosts(SpellAbility ability){
        if(!fullHumanChoices)return ComputerUtilCost.canPayCost(ability,local,false);
        actionProbeDepth++;
        try{return canPayHumanResources(ability);}finally{actionProbeDepth--;}
    }
    static boolean canPayHumanResources(SpellAbility ability){
        if(ability.getPayCosts()==null)return true;
        // ComputerUtilCost also makes strategic AI decisions (including a
        // random refusal to spend a planeswalker's last loyalty). Human action
        // availability must depend on original rules/resources only.
        for(var part:ability.getPayCosts().getCostParts())if(!(part instanceof forge.game.cost.CostPartMana) && !part.canPay(ability,local,false))return false;
        if(!ability.getPayCosts().hasManaCost())return true;
        var mana=ComputerUtilMana.calculateManaCost(ability.getPayCosts(),ability,local,true,0,false);
        // Even a printed zero can be taxed. Adjust through Forge first, then
        // avoid planning hundreds of mana sources for an already-paid cost.
        if(mana.isPaid() || ComputerUtilMana.canPayManaCost(mana,ability,local,false))return true;
        int life=0;
        for(var shard:new ArrayList<>(mana.getUnpaidShards()))if(shard.isPhyrexian()){mana.decreaseShard(shard,1);life+=2;}
        if(life>0 && local.canPayLife(life,false,ability) && ComputerUtilMana.canPayManaCost(mana,ability,local,false))return true;
        // The original human payment allows K'rrik even with no untapped mana
        // source; the AI planner exits early in that case. Probe partial life
        // payments on detached costs without choosing or spending for the player.
        if(local.hasKeyword("PayLifeInsteadOf:B")){
            var black=ComputerUtilMana.calculateManaCost(ability.getPayCosts(),ability,local,true,0,false);
            int count=black.getUnpaidShards(forge.card.mana.ManaCostShard.BLACK);
            for(int paid=1;paid<=count;paid++){
                black.decreaseShard(forge.card.mana.ManaCostShard.BLACK,1);
                if(local.canPayLife(paid*2,false,ability) && ComputerUtilMana.canPayManaCost(black,ability,local,false))return true;
            }
        }
        return false;
    }
    static SpellAbility castAbility(Card c) {
        if(fullHumanChoices){List<SpellAbility> choices=humanCastOptions(c);return choices.isEmpty()?null:choices.get(0);}
        boolean commander=commanderGame() && c.isRealCommander() && BRAWL_COMMANDERS.contains(c.getName());
        if ((!ADMITTED_CARDS.contains(c.getName()) && !commander) || c.isLand() || (!c.isInZone(ZoneType.Hand) && !c.isInZone(ZoneType.Graveyard) && !(commander && c.isInZone(ZoneType.Command))) || c.getController()!=local)return null;
        for(SpellAbility base:c.getSpellAbilities())if(base.isSpell()){
            base.setActivatingPlayer(local);var choices=new ArrayList<SpellAbility>();choices.add(base);
            if(c.isInZone(ZoneType.Graveyard) || commander && c.isInZone(ZoneType.Command))choices.addAll(GameActionUtil.getAlternativeCosts(base,local,false));
            for(SpellAbility a:choices){a.setActivatingPlayer(local);if(a.canPlay() && canPayHumanCosts(a) && (!a.usesTargeting() || a.getTargetRestrictions().getNumCandidates(a)>0))return a;}
        }
        return null;
    }
    static List<SpellAbility> humanCastOptions(Card c){
        List<SpellAbility> choices=new ArrayList<>();
        boolean admitted=ADMITTED_CARDS.contains(c.getName()) || c.getPaperCard()!=null && ADMITTED_CARDS.contains(c.getPaperCard().getName());
        boolean commander=commanderGame() && c.isRealCommander() && BRAWL_COMMANDERS.contains(c.getName());
        if(!admitted && !commander)return choices;
        for(SpellAbility a:c.getAllPossibleAbilities(local,false))if(a.isSpell()){
            a.setActivatingPlayer(local);if(a.canPlay() && canPayHumanCosts(a) && hasHumanAnnouncementTargets(a))choices.add(a);
        }
        return choices;
    }
    static boolean hasHumanAnnouncementTargets(SpellAbility ability){
        // Every required announcement target must exist, including subabilities.
        if(hasAvailableTargets(ability) && targetChainHasCandidates(ability))return true;
        // Optional gift can replace a narrow target clause with a broader
        // subability. Probe the original cost copy, then leave the real choice
        // to PlaySpellAbility's announcement/payment sequence.
        var probe=ability.copy();
        for(var optional:GameActionUtil.getOptionalCostValues(probe))if(optional.getType()==forge.game.spellability.OptionalCost.PromiseGift){
            var giftedHost=forge.game.card.CardCopyService.getLKICopy(ability.getHostCard());
            if(giftedHost.getView()==ability.getHostCard().getView())throw new UnsupportedOperationException("Gift availability needs an independent card view");
            var gifted=GameActionUtil.addOptionalCosts(probe.copy(giftedHost,local,false),List.of(optional));
            // Count$PromisedGift reads the host's cast ability, not its gift
            // recipient. Attach only on the detached preview card.
            giftedHost.setCastSA(gifted);
            if(!canPayHumanCosts(gifted))continue;
            var gift=gifted.getPayCosts().getCostParts().stream().filter(p->p instanceof forge.game.cost.CostPromiseGift).map(p->(forge.game.cost.CostPromiseGift)p).findFirst().orElseThrow();
            for(Player recipient:gift.getPotentialPlayers(local,gifted)){
                giftedHost.setPromisedGift(recipient);
                if(targetChainHasCandidates(gifted))return true;
            }
        }
        // An unannounced X is not zero for availability purposes. For an exact
        // mana-value target, the finite set of current card mana values covers
        // every possible satisfying X; do not choose X for the player.
        if(ability.getPayCosts()!=null && ability.getPayCosts().hasXInAnyCostPart() && ability.getParamOrDefault("ValidTgts","").contains("cmcEQX")){
            var bounds=forge.game.ability.AbilityUtils.getAnnouncementBounds(ability,"X");Set<Integer> values=new TreeSet<>();
            for(Card card:game.getCardsInGame())values.add(card.getCMC());
            for(int x:values)if(x>=bounds.getMinimum() && x<=bounds.getMaximum()){
                var announced=ability.copy();announced.setXManaCostPaid(x);
                if(canPayHumanCosts(announced) && targetChainHasCandidates(announced))return true;
            }
        }
        return false;
    }
    static boolean targetChainHasCandidates(SpellAbility ability){
        int depth=0;
        for(var part=ability;part!=null;part=part.getSubAbility()){
            if(++depth>64)throw new UnsupportedOperationException("Availability target chain exceeds its bound");
            if(part.usesTargeting() && part.getMinTargets()>0 && part.getTargetRestrictions().getNumCandidates(part)<part.getMinTargets())return false;
        }
        return true;
    }
    // Only the hand spell selected by this explicit cast request can cancel
    // its own X announcement. Never extend that permission to nested plays.
    static SpellAbility announcingHandSpell;
    static Integer unpaidHandSpellX;
    static String castRejection(String fallback){
        return unpaidHandSpellX!=null && unpaidHandSpellX>0
            ?"Could not pay the mana cost for X = "+unpaidHandSpellX+". Try a smaller value or check your mana sources."
            :fallback;
    }
    static boolean playHumanDeclaration(SpellAbility spell){
        if(announcingHandSpell!=null || !spell.isSpell() || !spell.isBasicSpell() || spell.isCopied() ||
           currentRequest==null || !currentRequest.has("op") || !"cast_spell".equals(currentRequest.get("op").getAsString()) ||
           spell.getHostCard().getId()!=currentRequest.get("forgeId").getAsInt() || !spell.getHostCard().isInZone(ZoneType.Hand) ||
           spell.getPayCosts()==null || !spell.getPayCosts().isOnlyManaCost() || spell.getPayCosts().getTotalMana().countX()==0)
            return forge.game.player.PlaySpellAbility.playSpellAbility(local.getController(),local,spell);
        announcingHandSpell=spell;
        try{return forge.game.player.PlaySpellAbility.playSpellAbility(local.getController(),local,spell);}
        finally{announcingHandSpell=null;}
    }
    static SpellAbility chooseHumanCastAbility(Card c){
        List<SpellAbility> choices=probeAction(c,"cast-options",()->humanCastOptions(c));
        if(choices==null || choices.isEmpty())return null;
        return choices.size()==1?choices.get(0):optionChoice("Choose how to cast "+c.getName(),choices,1,1,a->a.getCardState().getName()+": "+a.toString()+" ["+a.getPayCosts()+"]",null).get(0);
    }
    // Retain the actual source of floating mana. The first printed ability can
    // be unrelated (e.g. a shock land's enters-tapped replacement). Leave the
    // identity absent if the producing ability has no native mapping.
    static int producedManaAbility(Mana mana){
        var part=mana.getManaAbility();
        if(part==null || mana.getSourceCard()==null)return 0;
        SpellAbility ability=part.getSourceSA();
        if(ability==null || !ability.isManaAbility() || ability.getHostCard()==null
            || ability.getHostCard().getId()!=mana.getSourceCard().getId())return 0;
        return nativeAbility(ability,ability.isTrigger());
    }
    static int nativeAbility(SpellAbility a,boolean triggered){
        // Gained planeswalker abilities retain their source rule identity.
        // Matching the recipient's API first aliases all gained Draw abilities.
        if(fullHumanChoices && a.getOriginalAbility()!=null && a.getOriginalAbility()!=a){
            int original=nativeAbility(a.getOriginalAbility(),triggered);if(original!=0)return original;
        }
        if(fullHumanChoices && a.getOriginalHost()!=null && !presentationKey(a.getOriginalHost()).equals(presentationKey(a.getHostCard()))){
            int original=nativeAbilityFromBinding(a,triggered,ABILITY_BINDINGS.get(presentationKey(a.getOriginalHost())));if(original!=0)return original;
        }
        var binding=ABILITY_BINDINGS.get(presentationKey(a.getHostCard()));
        int id=nativeAbilityFromBinding(a,triggered,binding);
        if(id==0 && fullHumanChoices && a.getOriginalHost()!=null && a.getOriginalHost()!=a.getHostCard())id=nativeAbilityFromBinding(a,triggered,ABILITY_BINDINGS.get(presentationKey(a.getOriginalHost())));
        if(id==0 && fullHumanChoices && a.getGrantorStatic()!=null)id=nativeAbilityFromBinding(a,triggered,ABILITY_BINDINGS.get(presentationKey(a.getGrantorStatic().getHostCard())));
        return id;
    }
    static SpellAbility copyExpiryOrigin(SpellAbility a){
        var trigger=a.getTrigger();if(trigger==null)return null;
        var spawning=trigger.getSpawningAbility();
        var rule=a instanceof forge.game.trigger.WrappedAbility wrapped?wrapped.getWrappedAbility():a;
        return spawning!=null && spawning.getApi()==forge.game.ability.ApiType.CopyPermanent && "Exile".equals(spawning.getParam("AtEOT"))
            && "Phase".equals(trigger.getParam("Mode")) && "End Of Turn".equals(trigger.getParam("Phase"))
            && rule.getApi()==forge.game.ability.ApiType.ChangeZone && "DelayTriggerRememberedLKI".equals(rule.getParam("Defined"))
            && "Battlefield".equals(rule.getParam("Origin")) && "Exile".equals(rule.getParam("Destination"))?spawning:null;
    }
    static int nativeAbilityFromBinding(SpellAbility a,boolean triggered,JsonObject binding){
        if(binding==null)return 0;
        if(triggered && copyExpiryOrigin(a)!=null && binding.has("copyExpiryTrigger"))return binding.get("copyExpiryTrigger").getAsInt();
        if(triggered && a.getTrigger()!=null){
            var triggers=binding.getAsJsonObject("triggerDescriptions");
            String description=a.getTrigger().getParam("TriggerDescription");
            if(triggers!=null && description!=null && triggers.has(description))return triggers.get(description).getAsInt();
            // Forge constructs this delayed trigger from the activated ability's
            // exact SpellDescription (Narset's rebound grant, for example).
            var descriptions=binding.getAsJsonObject("descriptions");
            if("DelayedTrigger".equals(a.getTrigger().getParam("AB")) && descriptions!=null && description!=null && descriptions.has(description))return descriptions.get(description).getAsInt();
            // CardFactoryUtil's pinned Rebound replacement creates this exact
            // delayed Play rule after the granted keyword has left the stack.
            var trigger=a.getTrigger();
            var rule=a instanceof forge.game.trigger.WrappedAbility wrapped?wrapped.getWrappedAbility():a;
            // Earthbend's generated return keeps the exact ability that created it.
            var spawning=trigger.getSpawningAbility();
            if(spawning!=null && spawning.getApi()==forge.game.ability.ApiType.Earthbend
                && "When it dies or is exiled, return it to the battlefield tapped.".equals(description)
                && "Battlefield".equals(trigger.getParam("Origin")) && "Card.IsTriggerRemembered".equals(trigger.getParam("ValidCard"))
                && ("ChangesZone".equals(trigger.getParam("Mode")) && "Graveyard".equals(trigger.getParam("Destination")) || "Exiled".equals(trigger.getParam("Mode")))
                && rule.getApi()==forge.game.ability.ApiType.ChangeZone && "DelayTriggerRemembered".equals(rule.getParam("Defined"))
                && "Battlefield".equals(rule.getParam("Destination")) && "True".equals(rule.getParam("Tapped")))return nativeAbility(spawning,spawning.isTrigger());
            if(binding.has("reboundDelayedTrigger") && "DelayedTrigger".equals(trigger.getParam("DB")) && "Phase".equals(trigger.getParam("Mode")) && "Upkeep".equals(trigger.getParam("Phase")) && "You".equals(trigger.getParam("ValidPlayer")) && "You".equals(trigger.getParam("OptionalDecider")) && "Remembered".equals(trigger.getParam("RememberObjects")) && ("At the beginning of your next upkeep, you may cast "+rule.getCardState().toString()+" without paying its mana cost.").equals(description) && rule.getApi()==forge.game.ability.ApiType.Play)return binding.get("reboundDelayedTrigger").getAsInt();
        }
        var keyword=a.getKeyword();
        if(keyword==null && triggered && a.getTrigger()!=null)keyword=a.getTrigger().getKeyword();
        if(keyword!=null){
            var keywords=binding.getAsJsonObject("keywords");String key=keyword.getKeyword().name().replace("_","");
            if(keywords!=null && keywords.has(key))return keywords.get(key).getAsInt();
        }
        if(triggered && binding.has("trigger"))return binding.get("trigger").getAsInt();
        var descriptions=binding.getAsJsonObject("descriptions");
        if(descriptions!=null){
            if(descriptions.has(a.getDescription()))return descriptions.get(a.getDescription()).getAsInt();
            String description=a.getParam("SpellDescription");
            if(description!=null && descriptions.has(description))return descriptions.get(description).getAsInt();
        }
        var activated=binding.getAsJsonObject("activated");return activated!=null && a.getApi()!=null && activated.has(a.getApi().name())?activated.get(a.getApi().name()).getAsInt():0;
    }
    static SpellAbility activatedAbility(Card c,int nativeId){
        if(!ADMITTED_CARDS.contains(c.getName()) && !(fullHumanChoices && MAPPED_OBJECTS.contains(presentationKey(c))) || c.getController()!=local || !fullHumanChoices && !c.isInZone(ZoneType.Battlefield))return null;
        for(var a:c.getSpellAbilities())if(a.isActivatedAbility() && !a.isManaAbility() && nativeAbility(a,false)==nativeId){a.setActivatingPlayer(local);if(a.canPlay() && canPayHumanCosts(a) && (fullHumanChoices?hasHumanAnnouncementTargets(a):hasAvailableTargets(a)))return a;}
        return null;
    }
    static boolean hasAvailableTargets(SpellAbility a){return !a.usesTargeting() || fullHumanChoices && a.getMinTargets()==0 || a.getTargetRestrictions().getNumCandidates(a)>0;}
    static List<Map<String,Object>> manaCost(SpellAbility ability){
        if(ability.getActivatingPlayer()==null)ability.setActivatingPlayer(local);
        if(researchAdmission && !fullHumanChoices && (ability.isAnnouncing("X") || ability.getPayCosts()!=null && ability.getPayCosts().getCostParts().stream().anyMatch(part->part instanceof forge.game.cost.CostPartMana mana && mana.getMana().countX()>0)))throw new UnsupportedOperationException("Choosing X is not connected for "+ability.getHostCard().getName());
        var cost=ComputerUtilMana.calculateManaCost(ability.getPayCosts(),ability,local,true,0,false).toManaCost();
        var result=new ArrayList<Map<String,Object>>();if(cost.getGenericCost()>0)result.add(Map.of("color","Generic","count",cost.getGenericCost()));
        if(fullHumanChoices){
            for(var shard:cost){
                List<String> colors=new ArrayList<>();
                for(String symbol:shard.toString().replace("{","").replace("}","").split("/"))colors.add(switch(symbol){
                    case "W"->"White";case "U"->"Blue";case "B"->"Black";case "R"->"Red";case "G"->"Green";case "C"->"Colorless";case "P"->"Phyrexian";case "2"->"TwoGeneric";case "S"->"Snow";case "X"->"X";default->throw new UnsupportedOperationException("Unmapped source cost symbol "+symbol);
                });
                result.add(Map.of("colors",colors,"count",1));
            }
            return result;
        }
        Map<String,Integer> colors=new LinkedHashMap<>();for(var shard:cost){String color=switch(shard.toString()){case "{W}"->"White";case "{U}"->"Blue";case "{B}"->"Black";case "{R}"->"Red";case "{G}"->"Green";case "{C}"->"Colorless";default->throw new UnsupportedOperationException("Unmapped cost shard "+shard);};colors.merge(color,1,Integer::sum);}
        for(var e:colors.entrySet())result.add(Map.of("color",e.getKey(),"count",e.getValue()));return result;
    }
    static boolean selectHumanTargets(SpellAbility spell){
        if(researchAdmission && spell.getPayCosts()!=null)for(var part:spell.getPayCosts().getCostParts()){
            if(part instanceof forge.game.cost.CostPartMana || part instanceof forge.game.cost.CostTap || part instanceof forge.game.cost.CostSacrifice && part.payCostFromSource())continue;
            unsupportedDecision="Unmapped human payment choice: "+part.getClass().getSimpleName();throw new UnsupportedOperationException(unsupportedDecision);
        }
        // ComputerUtil.playStack pays and stacks an already prepared ability; it
        // does not perform the human casting announcement step. Forge's own
        // PlaySpellAbility calls CharmEffect.makeChoices before target selection.
        // Keep this new path research-only until the native client accepts it.
        if(researchAdmission && spell.getApi()==forge.game.ability.ApiType.Charm){
            if(spell.isAnnouncing("X"))throw new UnsupportedOperationException("Modal X announcement is not mapped");
            if(!forge.game.ability.effects.CharmEffect.makeChoices(spell))return false;
        }
        int depth=0;
        for(SpellAbility part=spell;part!=null;part=part.getSubAbility()){
            if(++depth>64)throw new UnsupportedOperationException("Ability chain exceeds mapped target depth");
            if(!selectHumanTargetsForPart(part))return false;
        }
        return true;
    }
    // An optional display hint for this target step only. A card name or a
    // list of currently legal objects alone cannot identify its target rule.
    static String singleTargetRule(SpellAbility part,Collection<forge.game.GameObject> offered){
        if(targetMinimum!=1 || targetMaximum!=1 || offered.isEmpty() || part.getActivatingPlayer()!=local ||
           part.getTargetingPlayer()!=null && part.getTargetingPlayer()!=local || part.isDividedAsYouChoose())return null;
        var restrictions=part.getTargetRestrictions();
        if(restrictions==null || restrictions.getZone()==null)return null;
        String[] valid=restrictions.getValidTgts();
        if(valid==null || valid.length!=1 || valid[0]==null || restrictions.isRandomTarget())return null;
        String rule=valid[0];
        if(rule.equals("Player") || rule.equals("Opponent"))
            return offered.stream().allMatch(t->t instanceof Player p && (rule.equals("Player") || p.isOpponentOf(local)))?rule:null;
        if(restrictions.getZone().equals(List.of(ZoneType.Stack))){
            if(!"Spell".equals(part.getParam("TargetType")) || !offered.stream().allMatch(t->t instanceof SpellAbility sa && sa.isSpell()))return null;
            return switch(rule){case "Card","Creature","Card.nonCreature"->rule;default->null;};
        }
        if(!restrictions.getZone().equals(List.of(ZoneType.Battlefield)) ||
           !offered.stream().allMatch(t->t instanceof Card c && c.isInZone(ZoneType.Battlefield)))return null;
        return switch(rule){
            case "Creature","Creature.YouCtrl","Creature.OppCtrl","Creature.YouDontCtrl","Permanent","Permanent.nonLand","Land","Artifact","Enchantment"->rule;
            default->null;
        };
    }
    static boolean selectHumanTargetsForPart(SpellAbility spell){
        return selectHumanTargetsForPart(spell,null,null);
    }
    static boolean selectHumanTargetsForPart(SpellAbility spell,java.util.function.Predicate<forge.game.GameObject> filter,Integer exactCount){
        if(!spell.usesTargeting())return true;
        SpellAbility root=spell.getRootAbility();
        targetSourceContext=choiceSource(root);
        mandatoryTriggerTarget=root.isTrigger() && root.isMandatory();
        targetSourceId=spell.getHostCard().getId();targetSourceAbilityId=nativeAbility(root,root.isTrigger());targetMinimum=spell.getMinTargets();targetMaximum=spell.getMaxTargets();targetCancelled=false;
        if(exactCount!=null)targetMinimum=targetMaximum=exactCount;
        if(spell.isDividedAsYouChoose()){
            Integer total=spell.getDividedValue();
            if(total==null || total<0)throw new UnsupportedOperationException("Forge did not initialize the divided allocation");
            // Like TargetSelection, zero to divide ends targeting immediately.
            if(total==0){spell.resetTargets();return true;}
            targetMaximum=Math.min(targetMaximum,total);
        }
        if(targetMaximum==0){spell.resetTargets();return true;}
        if(root.isTrigger() && targetSourceAbilityId==0)throw new UnsupportedOperationException("Unmapped native triggered target ability from "+spell.getHostCard().getName());
        JsonArray options=new JsonArray();
        Map<Integer,forge.game.GameObject> offered=new LinkedHashMap<>();
        if(spell.getTargetRestrictions().getZone().contains(ZoneType.Stack)){
            for(var entry:game.getStack())if(spell.canTargetSpellAbility(entry.getSpellAbility()) && (filter==null || filter.test(entry.getSpellAbility()))){
                if(!fullHumanChoices && !entry.isSpell())throw new UnsupportedOperationException("Stack ability targeting needs a separate native ability identity");
                SpellAbility target=entry.getSpellAbility();int id=entry.isSpell()?target.getHostCard().getId():-1-entry.getId();offered.put(id,target);
                JsonObject option=new JsonObject();option.addProperty("forgeId",id);option.addProperty("stackInstanceId",entry.getId());option.addProperty("targetKind","spell");options.add(option);
            }
        }
        if(!spell.getTargetRestrictions().getZone().equals(List.of(ZoneType.Stack)))
        for(GameEntity target:spell.getTargetRestrictions().getAllCandidates(spell)){
            // A spell on the stack is targeted as its live SpellAbility, never
            // as the host card (nor the card currently being announced).
            if(target instanceof Card card && card.isInZone(ZoneType.Stack))continue;
            if(filter!=null && !filter.test(target))continue;
            JsonObject o=new JsonObject();int id;
            if(target instanceof Card card){id=card.getId();o.addProperty("targetKind","card");}
            else if(target instanceof Player player){int seat=seat(player);id=-1000000-seat;o.addProperty("targetKind","player");o.addProperty("targetSeat",seat);}
            else throw new UnsupportedOperationException("Unmapped target entity type");
            if(offered.putIfAbsent(id,target)!=null)throw new IllegalStateException("Duplicate target identity");o.addProperty("forgeId",id);options.add(o);
        }
        if(options.size()<targetMinimum)return false;
        if(fullHumanChoices && options.isEmpty() && targetMinimum==0){spell.resetTargets();return true;}
        if(filter==null && exactCount==null){
            String rule=singleTargetRule(spell,offered.values());
            if(rule!=null)targetSourceContext.addProperty("targetRule",rule);
        }
        targetOptionRefresh=values->{
            var selected=validatedHumanTargets(spell,values,offered,filter,false);var previous=spell.getTargets();spell.setTargets(selected);
            try{
                Set<Integer> ids=new HashSet<>();for(JsonElement value:values)ids.add(choiceInteger(value.getAsJsonObject(),"forgeId"));
                JsonArray legal=new JsonArray();for(JsonElement value:options){int id=value.getAsJsonObject().get("forgeId").getAsInt();
                    if(ids.contains(id) || values.size()<targetMaximum && humanCanTarget(spell,offered.get(id),filter))legal.add(value.deepCopy());
                }return legal;
            }finally{spell.setTargets(previous);}
        };
        try{waitForDecision("targets",options,values->spell.setTargets(validatedHumanTargets(spell,values,offered,filter,true)));}
        finally{targetOptionRefresh=null;}
        if(targetCancelled || game.isGameOver() || !spell.isTargetNumberValid())return false;
        if(spell.isDividedAsYouChoose())assignDividedTargets(spell);
        return !targetCancelled && !game.isGameOver();
    }
    static boolean humanCanTarget(SpellAbility spell,forge.game.GameObject target,java.util.function.Predicate<forge.game.GameObject> filter){
        if(target==null || filter!=null && !filter.test(target))return false;
        if(target instanceof SpellAbility ability){
            boolean live=false;for(var entry:game.getStack())if(entry.getSpellAbility()==ability)live=true;
            return live && spell.canTargetSpellAbility(ability);
        }
        return target instanceof GameEntity entity && spell.canTarget(entity);
    }
    static forge.game.spellability.TargetChoices validatedHumanTargets(SpellAbility spell,JsonArray values,Map<Integer,forge.game.GameObject> offered,java.util.function.Predicate<forge.game.GameObject> filter,boolean complete){
        if(values.size()>targetMaximum || complete && values.size()<targetMinimum)throw new IllegalArgumentException("Forge target count is outside its bounds");
        var previous=spell.getTargets();spell.resetTargets();
        try{
            Set<Integer> unique=new HashSet<>();
            for(JsonElement value:values){int id=choiceInteger(value.getAsJsonObject(),"forgeId");var target=offered.get(id);
                if(!unique.add(id) || !humanCanTarget(spell,target,filter))throw new IllegalArgumentException("Forge rejected target or target combination");
                spell.getTargets().add(target);
            }
            if(complete && !spell.isTargetNumberValid())throw new IllegalArgumentException("Forge rejected submitted targets");
            return spell.getTargets().clone();
        }finally{spell.setTargets(previous);}
    }
    static void assignDividedTargets(SpellAbility spell){
        int total=spell.getDividedValue(),count=spell.getTargets().size();
        if(count==0)return; // "up to" permits choosing none.
        if(count>total)throw new IllegalArgumentException("Every divided target needs at least one");
        if(count==1 || count==total){for(var target:spell.getTargets())spell.addDividedAllocation(target,count==1?total:1);return;}
        if(spell.getApi()!=forge.game.ability.ApiType.DealDamage)throw new UnsupportedOperationException("Native divided allocation is only connected for damage");
        damageSourceId=spell.getHostCard().getId();damageTotal=total;damagePolicy="divided-spell";damageCanCancel=!(spell.getRootAbility().isTrigger() && spell.getRootAbility().isMandatory());
        Map<Integer,forge.game.GameObject> offered=new LinkedHashMap<>();JsonArray options=new JsonArray();int index=0;
        for(var target:spell.getTargets()){
            JsonObject option=new JsonObject();int id;
            if(target instanceof Card card){id=card.getId();option.addProperty("targetKind","card");}
            else if(target instanceof Player player){int seat=seat(player);id=-1000000-seat;option.addProperty("targetKind","player");option.addProperty("targetSeat",seat);}
            else throw new UnsupportedOperationException("Divided damage requires a card or player recipient");
            offered.put(id,target);option.addProperty("forgeId",id);option.addProperty("minimumDamage",1);option.addProperty("assignedDamage",++index==count?total-count+1:1);options.add(option);
        }
        waitForDecision("assign_damage",options,values->{
            if(values==null || values.size()!=offered.size())throw new IllegalArgumentException("Assign to every chosen target exactly once");
            Map<Integer,Integer> selected=new LinkedHashMap<>();long sum=0;
            for(JsonElement raw:values){JsonObject value=raw.getAsJsonObject();choiceFields(value,"forgeId","amount");int id=choiceInteger(value,"forgeId"),amount=choiceInteger(value,"amount");
                if(!offered.containsKey(id) || selected.putIfAbsent(id,amount)!=null || amount<1 || amount>total)throw new IllegalArgumentException("Invalid divided allocation");sum+=amount;
            }
            if(sum!=total)throw new IllegalArgumentException("Assign the exact announced total");
            for(var entry:selected.entrySet())spell.addDividedAllocation(offered.get(entry.getKey()),entry.getValue());
        });
    }
    static String fidelityGap() {
        if(!unsupportedDecision.isEmpty())return unsupportedDecision;
        for(var entry:game.getStack())if(!entry.isSpell() && !Set.of("Impassioned Orator","Hare Apparent").contains(entry.getSourceCard().getName()) && nativeAbility(entry.getSpellAbility(),entry.isTrigger())==0)return "Unmapped stack ability from "+entry.getSourceCard().getName();
        return "";
    }
    static Card findCard(int id){for(Card c:game.getCardsInGame())if(c.getId()==id)return c;throw new IllegalArgumentException("Unknown Forge card "+id);}

    static void remember(JsonObject request,JsonObject response) throws Exception {
        String id=request.get("id").getAsString();
        // Attach the number only to the failed declaration's own refusal.
        // Cancellations, unrelated errors and successful requests stay unchanged.
        if(!response.get("accepted").getAsBoolean() && unpaidHandSpellX!=null && unpaidHandSpellX>0 &&
           request.has("op") && Set.of("cast_spell","submit_choice").contains(request.get("op").getAsString()) &&
           response.has("reason") && response.get("reason").isJsonPrimitive() &&
           castRejection("").equals(response.get("reason").getAsString()))response.addProperty("unpaidX",unpaidHandSpellX);
        acceptedRequests.put(id,response);requestBodies.put(id,request.deepCopy());
        if(journal!=null){journal.println(new Gson().toJson(Map.of("request",request,"response",response)));journal.flush();}
        write(ipc.resolve("responses").resolve(id+".json"),response);
    }
    static JsonObject response(JsonObject request,boolean accepted,String reason){
        return response(request,accepted,reason,JSON.toJsonTree(multiplayer?viewFor(request.get("seat").getAsInt()):snapshot(accepted && deferActionOffers(request))));
    }
    static JsonObject response(JsonObject request,boolean accepted,String reason,JsonElement boundaryState){
        JsonObject r=new JsonObject();r.addProperty("id",request.get("id").getAsString());r.addProperty("session",SESSION);r.addProperty("accepted",accepted);r.addProperty("reason",reason);r.add("state",boundaryState);return r;
    }
    // Normal games remain inside Match.startGame on this one owner thread. The
    // controller waits here, then returns a real ability (or null for a pass) to
    // Forge's own priority loop. Acknowledgements are published at its next stable
    // controller boundary, never from a second rules thread.
    static JsonElement finishLiveRequests() throws Exception {
        if(!normalGame())return null;
        // Acknowledge and publish the same immutable single-player boundary.
        // Multiplayer retains its separate private viewer projections.
        JsonElement boundaryState=!multiplayer && !deferredSubmissions.isEmpty()?JSON.toJsonTree(snapshot(deferActionOffers(deferredSubmissions.get(deferredSubmissions.size()-1)))):null;
        for(JsonObject request:deferredSubmissions){String failure=failedPlays.remove(request.get("id").getAsString());String reason=failure==null?"Forge reached the next controller boundary":failure;remember(request,boundaryState==null?response(request,failure==null,reason):response(request,failure==null,reason,boundaryState));}
        deferredSubmissions.clear();
        return boundaryState;
    }
    // After elimination, pause until the human chooses to watch. Spectator
    // advances release one real AI priority boundary at a time, so the native
    // renderer can finish presenting before Forge continues on its owner thread.
    static void waitForPodExit(){
        if(game.isGameOver())return;
        try{
            decision=null;retireFile(ipc.resolve("decision.json"));publishState(finishLiveRequests());
            while(!Files.exists(ipc.resolve("stop.request"))){
                try(var paths=Files.list(ipc.resolve("requests"))){
                    for(Path path:paths.filter(p->p.toString().endsWith(".json")).sorted().toList()){
                        JsonObject request=JsonParser.parseString(Files.readString(path)).getAsJsonObject();
                        String id=request.get("id").getAsString();
                        if(!id.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalArgumentException("Invalid request ID");
                        JsonObject cached=acceptedRequests.get(id);
                        if(cached!=null)write(ipc.resolve("responses").resolve(id+".json"),requestBodies.get(id).equals(request)?cached:response(request,false,"request ID reused with different payload"));
                        else{
                            boolean owner=SESSION.equals(request.get("session").getAsString()) && request.get("seat").getAsInt()==1;
                            String op=request.get("op").getAsString();
                            boolean advance=owner && (op.equals("spectate") && !podSpectating && game.getAge().name().equals("Play") || op.equals("pass_priority") && podSpectating);
                            if(advance){
                                if(op.equals("spectate"))podSpectating=true;
                                currentRequest=request;deferredSubmissions.add(request.deepCopy());Files.delete(path);return;
                            }
                            boolean accepted=owner && Set.of("snapshot","concede").contains(op);
                            remember(request,response(request,accepted,accepted?"Local Commander seat eliminated; watch the match or return Home":"This eliminated seat cannot perform gameplay actions"));
                        }
                        Files.delete(path);
                    }
                }
                requestWakeup.await(25);
            }
            throw new StopRequested();
        }catch(StopRequested ex){throw ex;}catch(Exception ex){throw new RuntimeException(ex);}
    }
    static List<SpellAbility> waitForPriority(){
        try{
            publishState(finishLiveRequests());
            while(!Files.exists(ipc.resolve("stop.request"))){
                try(var paths=Files.list(ipc.resolve("requests"))){
                    for(Path path:paths.filter(p->p.toString().endsWith(".json")).sorted().toList()){
                        JsonObject request=JsonParser.parseString(Files.readString(path)).getAsJsonObject();String id=request.get("id").getAsString();
                        if(!id.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalArgumentException("Invalid request ID");
                        JsonObject cached=acceptedRequests.get(id);
                        if(cached!=null){write(ipc.resolve("responses").resolve(id+".json"),requestBodies.get(id).equals(request)?cached:response(request,false,"request ID reused with different payload"));Files.delete(path);continue;}
                        SpellAbility selected=null;boolean advance=false;
                        try{
                            if(!SESSION.equals(request.get("session").getAsString()))throw new IllegalArgumentException("stale session");
                            if(!requestOwner(request))throw new IllegalArgumentException("wrong player");
                            applyTurnPreferences(request);
                            String op=request.get("op").getAsString();
                            if(!op.equals("snapshot") && !op.equals("concede") && !fidelityGap().isEmpty())throw new UnsupportedOperationException(fidelityGap());
                            if(op.equals("snapshot")){remember(request,response(request,true,"snapshot at priority"));}
                            else if(op.equals("concede")){(multiplayer?playerAtSeat(request.get("seat").getAsInt()):local).concede();priorityChecks.invoke(game.getPhaseHandler());advance=true;}
                            else if(op.equals("pass_priority"))advance=true;
                            else {
                                Card card=findCard(request.get("forgeId").getAsInt());
                                if(op.equals("play_land")){
                                    if(fullHumanChoices){var lands=probeAction(card,"land",()->humanLandOptions(card));if(lands!=null && !lands.isEmpty())selected=lands.get(0);}
                                    else if(card.getController()==local && card.isInZone(ZoneType.Hand) && card.isLand() && ability(card).canPlay())selected=ability(card);
                                }
                                else if(op.equals("activate_mana"))selected=fullHumanChoices?humanManaAbility(card,request.get("abilityId").getAsInt()):manaAbility(card);
                                else if(op.equals("cast_spell"))selected=probeAction(card,"cast",()->{var a=castAbility(card);if(a!=null)manaCost(a);return a;});
                                else if(op.equals("activate_ability")){
                                    if(!request.has("abilityId") || !request.get("abilityId").isJsonPrimitive() || !request.getAsJsonPrimitive("abilityId").isNumber() || !request.get("abilityId").getAsString().matches("[1-9][0-9]{0,8}"))throw new IllegalArgumentException("Activation requires an exact positive integer ability identity");
                                    selected=probeAction(card,"activate",()->activatedAbility(card,request.get("abilityId").getAsInt()));
                                }
                                if(selected==null)throw new IllegalArgumentException("Forge rejected unavailable action at priority");
                                advance=true;
                            }
                        }catch(Exception ex){remember(request,response(request,false,ex.toString()));}
                        Files.delete(path);
                        if(advance){currentRequest=request;deferredSubmissions.add(request.deepCopy());if(commanderPod && local.hasLost())waitForPodExit();return selected==null?null:List.of(selected);}
                    }
                }
                requestWakeup.await(25);
            }
            throw new StopRequested();
        }catch(StopRequested ex){throw ex;}catch(Exception ex){throw new RuntimeException(ex);}
    }
    static void publishDecision() throws Exception {
        publishDecision(null);
    }
    static void publishDecision(JsonElement boundaryState) throws Exception {
        JsonElement state=!multiplayer && boundaryState!=null?boundaryState:JSON.toJsonTree(snapshot());
        JsonObject message=new JsonObject();message.addProperty("session",SESSION);message.addProperty("parentRequestId",currentRequest.get("id").getAsString());message.addProperty("token",decision.get("token").getAsString());message.add("state",state);
        write(ipc.resolve("decision.json"),message);publishState(state);
    }
    static void waitForDecision(String kind,JsonArray options,Consumer<JsonArray> submit){
        if(actionProbeDepth>0)throw new UnsupportedOperationException("A player choice ("+kind+") is required while checking this action; its availability adapter is not connected");
        try {
            decision=new JsonObject();decision.addProperty("kind",kind);decisionOwner=local;decision.addProperty("seat",inputSeat());decision.addProperty("token",UUID.randomUUID().toString());decision.add("options",options);decision.add("assignments",new JsonArray());
            if(kind.equals("choice")){if(sharedChoice==null)throw new IllegalStateException("Missing shared choice contract");decision.add("choice",sharedChoice.deepCopy());}
            if(kind.equals("discard") || kind.startsWith("mulligan"))decision.addProperty("count",discardCount);
            if(kind.equals("legend_rule"))decision.addProperty("count",1);
            if(kind.equals("order_cards")){decision.addProperty("count",options.size());decision.addProperty("destination",orderDecisionZone);decision.addProperty("orderSemantics","movement insertion order; graveyard bottom to top");}
            if(kind.startsWith("mulligan"))decision.addProperty("mulligans",mulligans);
            if(kind.equals("targets") && targetSourceContext!=null && targetSourceContext.has("targetRule"))
                decision.add("targetRule",targetSourceContext.get("targetRule"));
            if(kind.equals("targets")){decision.addProperty("sourceForgeId",targetSourceId);decision.addProperty("sourceAbilityId",targetSourceAbilityId);decision.addProperty("minTargets",targetMinimum);decision.addProperty("maxTargets",targetMaximum);decision.addProperty("canCancel",!mandatoryTriggerTarget);if(targetSourceContext!=null && targetSourceContext.has("pendingCopyObject"))decision.add("pendingCopyObject",targetSourceContext.get("pendingCopyObject").deepCopy());}
            if(kind.equals("assign_damage")){decision.addProperty("sourceForgeId",damageSourceId);decision.addProperty("totalDamage",damageTotal);decision.addProperty("policy",damagePolicy);decision.addProperty("canCancel",damagePolicy.equals("divided-spell") && damageCanCancel);}
            if(kind.equals("commander_return")){decision.addProperty("sourceForgeId",commanderDecisionId);decision.addProperty("fromZone",findCard(commanderDecisionId).getZone().getZoneType().name());decision.addProperty("choiceZone",commanderDecisionZone);}
            JsonElement boundaryState=finishLiveRequests();
            // A resolving spell may ask several consecutive questions. Publish
            // the previous answer at this stable controller boundary even in a
            // fixture, so the caller can answer the next question without a
            // circular wait for the entire original cast/resolution to finish.
            if(!normalGame()){
                for(JsonObject request:deferredSubmissions)remember(request,response(request,true,"Forge reached the next decision boundary"));
                deferredSubmissions.clear();
            }
            publishDecision(boundaryState);
            if(journal!=null){journal.println(new Gson().toJson(Map.of("event","decision-open","decision",decision)));journal.flush();}
            while(!Files.exists(ipc.resolve("stop.request"))){
                try(var paths=Files.list(ipc.resolve("requests"))){
                    for(Path path:paths.filter(p->p.toString().endsWith(".json")).sorted().toList()){
                        JsonObject request=JsonParser.parseString(Files.readString(path)).getAsJsonObject();String id=request.get("id").getAsString();
                        if(id.equals(currentRequest.get("id").getAsString()))continue;
                        if(!id.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalArgumentException("Invalid decision request ID");
                        JsonObject cached=acceptedRequests.get(id);
                        if(cached!=null){write(ipc.resolve("responses").resolve(id+".json"),requestBodies.get(id).equals(request)?cached:response(request,false,"request ID reused with different payload"));Files.delete(path);continue;}
                        boolean done=false;JsonObject reply;
                        try {
                            if(!SESSION.equals(request.get("session").getAsString()))throw new IllegalArgumentException("stale session");
                            if(!requestOwner(request))throw new IllegalArgumentException("wrong decision player");
                            applyTurnPreferences(request);
                            String op=request.get("op").getAsString();
                            if(op.equals("snapshot")){reply=response(request,true,"snapshot during decision");}
                            else if(op.equals("concede")){
                                (multiplayer?playerAtSeat(request.get("seat").getAsInt()):local).concede();priorityChecks.invoke(game.getPhaseHandler());
                                deferredSubmissions.add(request.deepCopy());done=true;reply=null;
                            }
                            else {
                                if(!decision.get("token").getAsString().equals(request.get("decisionToken").getAsString()))throw new IllegalArgumentException("stale decision token");
                                if(op.equals("cancel_targets") && kind.equals("targets") || op.equals("cancel_assign_damage") && kind.equals("assign_damage") && damagePolicy.equals("divided-spell")){
                                    if(kind.equals("targets")?mandatoryTriggerTarget:!damageCanCancel)throw new IllegalArgumentException("A mandatory triggered choice cannot be canceled");
                                    targetCancelled=true;deferredSubmissions.add(request.deepCopy());done=true;reply=null;
                                }
                                else if(op.equals("select_"+kind) && !kind.equals("choice") && !kind.equals("assign_damage") && !kind.equals("order_cards")){
                                    JsonArray assignments=kind.equals("discard") || kind.equals("mulligan_bottom")?new JsonArray():decision.getAsJsonArray("assignments").deepCopy();
                                    for(JsonElement value:request.getAsJsonArray("assignments")){
                                        JsonObject chosen=value.getAsJsonObject();int cardId=chosen.get("forgeId").getAsInt();JsonObject offered=null;
                                        for(JsonElement e:options)if(e.getAsJsonObject().get("forgeId").getAsInt()==cardId)offered=e.getAsJsonObject();
                                        if(offered==null)throw new IllegalArgumentException("card was not offered by Forge");
                                        if(kind.equals("attackers")){
                                            int target=chosen.get("targetSeat").getAsInt(),object=chosen.has("targetForgeId")?chosen.get("targetForgeId").getAsInt():0;
                                            boolean legal=target==0 && object==0;
                                            for(JsonElement item:offered.getAsJsonArray("attackTargets")){JsonObject r=item.getAsJsonObject();if(r.get("targetSeat").getAsInt()==target && r.get("targetForgeId").getAsInt()==object)legal=true;}
                                            if(!legal)throw new IllegalArgumentException("invalid attack recipient");
                                        } else if(kind.equals("blockers")){
                                            JsonArray ids=chosen.getAsJsonArray("attackerIds");if(ids.size()>1)throw new UnsupportedOperationException("multiple blocks per vanilla creature unsupported");
                                            for(JsonElement target:ids)if(!offered.getAsJsonArray("attackerIds").contains(target))throw new IllegalArgumentException("illegal blocker pairing");
                                        }
                                        for(int i=assignments.size()-1;i>=0;i--)if(assignments.get(i).getAsJsonObject().get("forgeId").getAsInt()==cardId)assignments.remove(i);
                                        if(!kind.equals("targets") || !chosen.has("selected") || chosen.get("selected").getAsBoolean())assignments.add(chosen.deepCopy());
                                    }
                                    if(kind.equals("targets") && targetOptionRefresh!=null)decision.add("options",targetOptionRefresh.apply(assignments));
                                    decision.add("assignments",assignments);reply=response(request,true,"updated "+kind+" selection");publishDecision();
                                } else if(op.equals("submit_"+kind)){
                                    if(kind.equals("choice") || kind.equals("mulligan") || kind.equals("starting_player") || kind.equals("assign_damage") || kind.equals("commander_return") || kind.equals("order_cards")){submit.accept(request.getAsJsonArray("assignments"));}
                                    else if(kind.equals("discard") || kind.equals("mulligan_bottom") || kind.equals("legend_rule")){
                                        JsonArray selected=request.has("assignments")?request.getAsJsonArray("assignments"):decision.getAsJsonArray("assignments");
                                        for(JsonElement e:selected)if(!options.asList().stream().anyMatch(o->o.getAsJsonObject().get("forgeId").equals(e.getAsJsonObject().get("forgeId"))))throw new IllegalArgumentException("discard card not offered");
                                        submit.accept(selected);
                                    }else submit.accept(decision.getAsJsonArray("assignments"));
                                    deferredSubmissions.add(request.deepCopy());done=true;reply=null;
                                } else throw new UnsupportedOperationException("Only the pending declaration can be changed now");
                            }
                        }catch(Exception ex){reply=response(request,false,ex.toString());}
                        Files.delete(path);
                        if(done){if(normalGame())currentRequest=request;decision=null;retireFile(ipc.resolve("decision.json"));if(commanderPod && local.hasLost())waitForPodExit();return;}
                        remember(request,reply);
                    }
                }
                requestWakeup.await(25);
            }
            if(normalGame())throw new StopRequested();
            throw new IllegalStateException("Stopped during a pending declaration");
        }catch(StopRequested ex){throw ex;}catch(Exception ex){throw new RuntimeException(ex);}
    }
    static boolean pendingChoiceReveals(int forgeId){if(multiplayer && decisionOwner!=local)return false;
        if(decision==null || !decision.has("kind") || !decision.get("kind").getAsString().equals("choice"))return false;
        JsonObject spec=decision.getAsJsonObject("choice");if(spec==null)return false;
        for(String field:List.of("options","revealed")){
            JsonArray views=spec.getAsJsonArray(field);if(views==null)continue;
            for(JsonElement item:views){
                JsonObject view=item.getAsJsonObject();
                if(view.has("forgeId") && view.get("forgeId").getAsInt()==forgeId && view.has("privateToSeat") && view.get("privateToSeat").getAsInt()==inputSeat() && view.has("label") &&
                   (!view.has("identityVisible") || view.get("identityVisible").getAsBoolean()))return true;
            }
        }
        return false;
    }
    static boolean deferActionOffers(JsonObject request){
        if(multiplayer || request==null || !request.has("op") || !request.get("op").isJsonPrimitive() || !request.getAsJsonPrimitive("op").isString() || !"pass_priority".equals(request.get("op").getAsString()) || !request.has("automaticRulesStep") || !request.get("automaticRulesStep").isJsonPrimitive() || !request.getAsJsonPrimitive("automaticRulesStep").isBoolean() || !request.get("automaticRulesStep").getAsBoolean())return false;
        var policy=request.get("deferActionOffers");if(policy==null || !policy.isJsonPrimitive() || !policy.getAsJsonPrimitive().isString() || game.getStack().isEmpty())return false;
        return policy.getAsString().equals("all") || policy.getAsString().equals("own") && game.getStack().peekAbility().getActivatingPlayer()==local;
    }
    static Map<String,Object> snapshot(){return snapshot(false);}
    static Map<String,Object> snapshot(boolean deferOffers) {
        unavailableActions.clear();
        boolean priorityReady=game.getAge()==GameStage.Play && !local.hasLost() && game.getPhaseHandler().getPriorityPlayer()==local && decision==null && !game.isGameOver() && fidelityGap().isEmpty();
        boolean offersDeferred=deferOffers && priorityReady && !game.getStack().isEmpty();
        boolean offersReady=priorityReady && !offersDeferred;
        List<Integer> legal=new ArrayList<>();
        if(offersReady)for(Card c:fullHumanChoices?humanActionCards():local.getCardsIn(ZoneType.Hand))if(fullHumanChoices?!humanLandOptions(c).isEmpty():c.isLand()&&ability(c).canPlay())legal.add(c.getId());
        Map<String,Object> result=new LinkedHashMap<>();
        if(offersDeferred)result.put("actionOffersDeferred",true);
        if(horde!=null)result.put("horde",horde.state());
        result.put("session",SESSION);result.put("scenario",scenario);result.put("events",events);result.put("decision",multiplayer && decisionOwner!=local?null:decision);result.put("phase",phaseName());result.put("stage",game.getAge().name());result.put("mulligans",mulligans);
        if(researchAdmission){result.put("keywordPresentationSchema",1);result.put("researchControls",Map.of("strictHumanCallbacks",local.getController() instanceof ResearchStrictController,"auditedAutomaticDecisions",researchCallbackAudit,"effectPresentationOrigins",researchEffectOrigins,"controllerIdentities",seatPlayers.stream().map(p->Map.of("seat",seat(p),"controllerIsAI",p.getController().isAI(),"playerIsAI",p.isAI())).toList()));result.put("researchTrace",researchTrace);}
        result.put("format",commanderMode?"commander-40":arenaBrawl?"arena-brawl":"practice");result.put("startingLifeTotal",local.getStartingLife());result.put("opponentStartingLifeTotal",opponent.getStartingLife());result.put("commanderDamageLimit",commanderMode?21:0);
        List<Map<String,Object>> commanderDamage=new ArrayList<>();for(Player p:seatPlayers)for(var entry:p.getCommanderDamage())commanderDamage.add(Map.of("seat",seat(p),"commanderForgeId",entry.getKey().getId(),"amount",entry.getValue()));result.put("commanderDamage",commanderDamage);result.put("command",zone(ZoneType.Command));result.put("exile",zone(ZoneType.Exile));
        result.put("freeMulliganCount",arenaBrawl || commanderPod?1:0);result.put("players",playerSnapshots());result.put("playerCount",seatPlayers.size());result.put("pod",commanderPod);result.put("attackLeft",tenPlayerPod && seatPlayers.stream().filter(p->!p.hasLost()).count()>4);
        result.put("randomSeed",randomSeed);if(localDeck!=null){result.put("localDeck",localDeck);result.put("opponentDeck",opponentDeck);}
        result.put("startingSeat",startingSeat);result.put("startingPlayerPolicy",startingPlayerPolicy);result.put("opponentKept",multiplayer?seatKept.getOrDefault(seat(opponent),false):opponentKept);result.put("opponentMulligans",opponentMulligans);
        result.put("prioritySeat",seat(game.getPhaseHandler().getPriorityPlayer()));
        result.put("activeSeat",game.getPhaseHandler().getPlayerTurn()==null?(startingSeat==0?1:startingSeat):seat(game.getPhaseHandler().getPlayerTurn()));
        result.put("spectating",commanderPod && podSpectating && local.hasLost());
        result.put("fidelityGap",fidelityGap());result.put("canPass",(priorityReady || commanderPod && podSpectating && local.hasLost() && !game.isGameOver()) && fidelityGap().isEmpty());
        result.put("turn",game.getPhaseHandler().getTurn());result.put("gameOver",game.isGameOver());
        result.put("life",local.getLife());result.put("opponentLife",opponent.getLife());
        result.put("playerCounters",seatPlayers.stream().map(p->Map.of("seat",seat(p),"counters",counters(p))).toList());
        result.put("winnerSeat",seatPlayers.stream().filter(Player::hasWon).mapToInt(ForgeLandEngine::seat).findFirst().orElse(0));
        result.put("localLost",local.hasLost());result.put("opponentLost",opponent.hasLost());
        result.put("lossReason",local.hasLost()?local.getOutcome().lossState.name():opponent.hasLost()?opponent.getOutcome().lossState.name():"");
        result.put("landsPlayed",local.getLandsPlayedThisTurn());result.put("maxLandPlays",local.getMaxLandPlays());
        List<Integer> legalCasts=new ArrayList<>();List<Object> castOffers=new ArrayList<>();
        List<Card> castCandidates=new ArrayList<>();
        if(fullHumanChoices)castCandidates.addAll(humanActionCards());else for(ZoneType z:new ZoneType[]{ZoneType.Hand,ZoneType.Command,ZoneType.Graveyard})castCandidates.addAll(local.getCardsIn(z));
        if(offersReady)for(Card c:castCandidates){
            var offer=probeAction(c,"cast",()->{var a=castAbility(c);return a==null?null:Map.<String,Object>of("forgeId",c.getId(),"manaCost",manaCost(a));});
            if(offer!=null){legalCasts.add(c.getId());castOffers.add(offer);}
        }
        result.put("castOffers",castOffers);
        List<Object> activations=new ArrayList<>();
        if(offersReady)for(ZoneType z:fullHumanChoices?new ZoneType[]{ZoneType.Battlefield,ZoneType.Hand,ZoneType.Graveyard,ZoneType.Exile,ZoneType.Command}:new ZoneType[]{ZoneType.Battlefield})for(Card c:local.getCardsIn(z)){
            // Commander ninjutsu has separate hand/command Forge abilities but
            // one native identity. Offer the currently legal variant once and
            // use that variant's actual cost, not the inactive zone's sibling.
            Set<Integer> offeredIds=new LinkedHashSet<>();
            for(var a:c.getSpellAbilities())if(a.isActivatedAbility() && !a.isManaAbility()){
                int nativeId=nativeAbility(a,false);if(nativeId!=0 && offeredIds.add(nativeId)){
                    var offer=probeAction(c,"activate",()->{var legalAbility=activatedAbility(c,nativeId);return legalAbility==null?null:Map.<String,Object>of("forgeId",c.getId(),"abilityId",nativeId,"api",legalAbility.getApi().name(),"manaCost",manaCost(legalAbility),"tap",legalAbility.getPayCosts().hasTapCost());});
                    if(offer!=null)activations.add(offer);
                }
            }
        }
        result.put("legalActivations",activations);
        result.put("legalCasts",legalCasts);result.put("stack",zone(ZoneType.Stack));
        result.put("hand",zone(ZoneType.Hand));result.put("battlefield",zone(ZoneType.Battlefield));result.put("graveyard",zone(ZoneType.Graveyard));result.put("legalLands",legal);
        List<Integer> legalMana=new ArrayList<>();
        List<Object> legalManaOffers=new ArrayList<>();
        if(offersReady)for(Card c:local.getCardsIn(ZoneType.Battlefield)){
            if(fullHumanChoices){
                // A granted mana ability can duplicate a printed one. Each
                // native action is identified by source and ability together.
                var abilities=c.getManaAbilities();
                Set<Integer> seen=abilities.size()>1?new HashSet<>():null;
                for(SpellAbility a:abilities){
                    int nativeId=nativeAbility(a,false);
                    if(nativeId==0 || seen!=null && !seen.add(nativeId))continue;
                    SpellAbility selected=probeAction(c,"mana",()->humanManaAbility(c,nativeId));
                    if(selected!=null){
                        if(!legalMana.contains(c.getId()))legalMana.add(c.getId());
                        int output=selected==a?fixedLandOffer(selected):0;
                        int life=selected==a && output==0 ? printedTapLife(selected):0;
                        int printed=life>0?printedManaMask(selected,true):0;
                        legalManaOffers.add(printed>0?Map.of("forgeId",c.getId(),"abilityId",nativeId,"tapLifeCost",life,"printedManaMask",printed)
                            :output>0?Map.of("forgeId",c.getId(),"abilityId",nativeId,"manaOfferMask",output)
                            :Map.of("forgeId",c.getId(),"abilityId",nativeId));
                    }
                }
            }else if(probeAction(c,"mana",()->manaAbility(c))!=null)legalMana.add(c.getId());
        }
        if(fullHumanChoices)result.put("legalManaOffers",legalManaOffers);
        result.put("unavailableActions",new ArrayList<>(unavailableActions.values()));
        if(game.isGameOver()){legal.clear();legalCasts.clear();legalMana.clear();}
        Map<Integer,Map<String,Object>> manaLots=new LinkedHashMap<>();
        for(Mana m:local.getManaPool()){
            int id=manaIds.computeIfAbsent(m,k->nextManaId++);var lot=manaLots.get(id);
            if(lot==null){lot=new LinkedHashMap<>();lot.put("id",id);lot.put("color",(int)m.getColor());lot.put("sourceForgeId",m.getSourceCard().getId());lot.put("sourcePresentationKey",presentationKey(m.getSourceCard()));lot.put("count",0);
                if(fullHumanChoices){int ability=producedManaAbility(m);if(ability>0)lot.put("sourceAbilityId",ability);}
                manaLots.put(id,lot);
            }
            lot.put("count",(int)lot.get("count")+1);
        }
        List<Object> mana=new ArrayList<>(manaLots.values());
        result.put("legalMana",legalMana);result.put("mana",mana);result.put("manaTotal",local.getManaPool().totalMana());
        List<Object> hidden=new ArrayList<>();for(Player p:seatPlayers)for(ZoneType z:new ZoneType[]{ZoneType.Library,ZoneType.Hand})
            if(!p.hasLost() && (p!=local || z!=ZoneType.Hand))for(Card c:p.getCardsIn(z)){
                if(fullHumanChoices && (c.mayPlayerLook(local) || pendingChoiceReveals(c.getId()))){
                    // A reveal callback grants a temporary view without changing
                    // mayPlayerLook. Serialize that exact Card, preserving its
                    // canonical token/copy identity rather than guessing from a label.
                    var known=card(c);known.put("privateChoice",true);known.put("privateToSeat",1);known.put("visibilityReason",c.mayPlayerLook(local)?"source-look-permission":"pending-source-choice");hidden.add(known);
                }else hidden.add(Map.of("forgeId",c.getId(),"arenaId",1000+c.getId(),"zone",z.name(),"owner",seat(p),"controller",seat(p)));
            }
        if(fullHumanChoices)for(Card c:game.getCardsIn(ZoneType.Exile))if(c.isFaceDown() && !c.mayPlayerLook(local))hidden.add(Map.of("forgeId",c.getId(),"arenaId",1000+c.getId(),"zone","Exile","owner",seat(c.getOwner()),"controller",seat(c.getController())));
        result.put("hidden",hidden);
        List<Object> stackAbilities=new ArrayList<>();List<Integer> stackOrder=new ArrayList<>();
        for(var entry:game.getStack()){
            if(entry.isSpell()){stackOrder.add(entry.getSourceCard().getId());continue;}
            int id=-1-entry.getId();Card source=entry.getSourceCard();int controller=seat(entry.getActivatingPlayer());
            if(fullHumanChoices && source.isImmutable() && !source.isEmblem()){
                Set<Integer> seen=new HashSet<>();
                while(source.isImmutable() && !source.isEmblem()){
                    if(!seen.add(source.getId()) || seen.size()>16)throw new UnsupportedOperationException("Cyclic stack effect source");
                    Card parent=source.getEffectSource();if(parent==null && source.getEffectSourceAbility()!=null)parent=source.getEffectSourceAbility().getHostCard();
                    if(parent==null)break;source=parent;
                }
            }
            // A resolved spell copy has ceased to exist; its delayed rule retains the original host.
            var expiry=fullHumanChoices?copyExpiryOrigin(entry.getSpellAbility()):null;
            if(expiry!=null && source.isCopiedSpell() && expiry.getOriginalHost()!=null && !expiry.getOriginalHost().isCopiedSpell())source=expiry.getOriginalHost();
            Map<String,Object> object=new LinkedHashMap<>();object.put("forgeId",id);object.put("arenaId",200000+entry.getId());object.put("stackInstanceId",entry.getId());object.put("sourceForgeId",source.getId());object.put("name",source.getName());object.put("zone","Stack");object.put("owner",controller);object.put("controller",controller);object.put("objectKind","ability");object.put("triggered",entry.isTrigger());
            if(!presentationKey(source).equals(source.getName()))object.put("presentationKey",presentationKey(source));
            object.put("abilityId",nativeAbility(entry.getSpellAbility(),entry.isTrigger()));
            object.put("targetForgeIds",entry.getTargetChoices().getTargetCards().stream().map(Card::getId).toList());
            List<Integer> targetSeats=new ArrayList<>();for(Player p:entry.getTargetChoices().getTargetPlayers())targetSeats.add(seat(p));object.put("targetSeats",targetSeats);
            stackAbilities.add(object);stackOrder.add(id);
        }
        result.put("stackAbilities",stackAbilities);result.put("stackOrder",stackOrder);
        if(multiplayer){result.put("multiplayer",true);result.put("viewerSeat",inputSeat());result.put("viewRevision",viewRevision);result.put("inputSeat",game.isGameOver()?0:decision!=null?seat(decisionOwner):seat(game.getPhaseHandler().getPriorityPlayer()));for(String key:List.of("researchControls","researchTrace","randomSeed","localDeck","opponentDeck"))result.remove(key);}
        result.put("scope",normalGame()?"Real Forge Match.startGame, shuffled practice decks, opening hands, London mulligans and full game loop. Starting-player policy: "+startingPlayerPolicy+"; admitted card allowlist only; no constructed deck-legality claim.":aiDuel()?"Seeded six-card hands and 24-card libraries; real Forge AI, phase loop, casts and combat. Admitted card allowlist only; use opening-duel for normal match startup.":"Seeded rules scenario; passive or scripted opponent; admitted card allowlist, native decisions and Forge phase loop. No general cards or normal match startup.");return result;
    }
    static JsonObject handle(JsonObject request) {
        JsonObject response=new JsonObject();response.addProperty("id",request.get("id").getAsString());response.addProperty("session",SESSION);
        boolean accepted=false;String reason="unsupported operation";
        try {
            if(!SESSION.equals(request.get("session").getAsString()))throw new IllegalArgumentException("stale session");
            if(!requestOwner(request))throw new IllegalArgumentException("wrong player");
            applyTurnPreferences(request);
            String op=request.get("op").getAsString();
            if(game.isGameOver() && !op.equals("snapshot"))throw new IllegalStateException("game is over");
            if(researchAdmission && !op.equals("snapshot") && !op.equals("concede") && !fidelityGap().isEmpty())throw new UnsupportedOperationException(fidelityGap());
            if(op.equals("snapshot")){accepted=true;reason="snapshot";}
            else if(op.equals("concede")){
                if(!requestOwner(request))throw new IllegalArgumentException("wrong player");
                if(game.isGameOver())throw new IllegalStateException("game is over");
                (multiplayer?playerAtSeat(request.get("seat").getAsInt()):local).concede();priorityChecks.invoke(game.getPhaseHandler());accepted=local.hasLost() || game.isGameOver();reason="Forge processed local concession";
            }
            else if(op.equals("play_land")) {
                if(!requestOwner(request))throw new IllegalArgumentException("wrong player");
                int id=request.get("forgeId").getAsInt();Card selected=null;
                for(Card c:fullHumanChoices?humanActionCards():local.getCardsIn(ZoneType.Hand))if(c.getId()==id)selected=c;
                if(selected==null)reason="card is not in an available land-play zone";
                else if(fullHumanChoices){var land=chooseHumanLandAbility(selected);accepted=land!=null && playHumanLand(land);reason=accepted?"Forge human land play completed":"Forge rejected or canceled land play";}
                else {
                    LandAbility land=ability(selected);
                    if(!selected.isLand()||!land.canPlay())reason="Forge LandAbility.canPlay rejected the action";
                    else {land.resolve();accepted=true;reason="Forge resolved LandAbility";}
                }
            }
            else if(op.equals("cast_spell")) {
                if(!requestOwner(request))throw new IllegalArgumentException("wrong player");
                Card selected=null;int id=request.get("forgeId").getAsInt();
                for(Card c:fullHumanChoices?game.getCardsInGame():local.getCardsIn(ZoneType.Hand))if(c.getId()==id)selected=c;
                Card chosenCard=selected;
                SpellAbility spell=chosenCard==null?null:probeAction(chosenCard,"cast",()->{var a=castAbility(chosenCard);if(a!=null)manaCost(a);return a;});
                if(spell==null)reason="Forge rejected unavailable supported creature spell";
                else if(fullHumanChoices){
                    targetCancelled=false;humanPaymentCancelled=false;unpaidHandSpellX=null;spell=chooseHumanCastAbility(chosenCard);boolean played=spell!=null && playHumanDeclaration(spell);
                    boolean canceled=targetCancelled || humanPaymentCancelled;
                    accepted=played || canceled;reason=played?"Forge human casting path completed":humanPaymentCancelled?"Controller canceled pending cast or payment":canceled?"Controller canceled pending cast before payment":castRejection("Forge human casting path canceled or rejected");
                }
                else if(!selectHumanTargets(spell)){accepted=targetCancelled;reason=targetCancelled?"Controller canceled pending cast before payment":"Target selection ended without casting";}
                else if(ComputerUtil.playStack(spell,local,game)){game.getPhaseHandler().setPriority(local);accepted=true;reason="Forge paid spell cost and placed supported spell on stack";}
                else reason="Forge could not pay casting cost";
            }
            else if(op.equals("pass_priority")) {
                if(request.get("seat").getAsInt()!=inputSeat() || game.getPhaseHandler().getPriorityPlayer()!=local)throw new IllegalArgumentException("wrong priority player");
                if(game.isGameOver())throw new IllegalStateException("game is over");
                if(!fidelityGap().isEmpty())throw new UnsupportedOperationException(fidelityGap());
                List<String> transitions=new ArrayList<>();int steps=0;
                do {
                    game.getPhaseHandler().mainLoopStep();
                    transitions.add(game.getPhaseHandler().getPhase().name()+":"+game.getPhaseHandler().getPriorityPlayer().getName());
                    if(++steps>32)throw new IllegalStateException("priority progression bound exceeded");
                } while(!game.isGameOver() && game.getPhaseHandler().getPriorityPlayer()!=local);
                response.add("phaseTransitions",JSON.toJsonTree(transitions));accepted=true;reason="Forge mainLoopStep processed local pass and passive opponent";
            }
            else if(op.equals("activate_mana")) {
                if(!requestOwner(request))throw new IllegalArgumentException("wrong player");
                Card selected=null;int id=request.get("forgeId").getAsInt();
                for(Card c:fullHumanChoices?game.getCardsInGame():local.getCardsIn(ZoneType.Battlefield))if(c.getId()==id)selected=c;
                SpellAbility mana=selected==null?null:fullHumanChoices?humanManaAbility(selected,request.get("abilityId").getAsInt()):manaAbility(selected);
                if(mana==null)reason="Forge rejected unavailable mana ability";
                else if(fullHumanChoices){
                    humanPaymentCancelled=false;
                    boolean played=forge.game.player.PlaySpellAbility.playSpellAbility(local.getController(),local,mana);
                    accepted=played || humanPaymentCancelled;
                    reason=played?"Forge human mana activation completed":humanPaymentCancelled?"Controller canceled mana activation during payment":"Forge human mana activation canceled or rejected";
                }
                else if(ComputerUtil.playNoStack(local,mana,game,false)){accepted=true;reason="Forge paid activation cost and resolved mana ability";}
                else reason="Forge could not pay mana activation cost";
            }
            else if(op.equals("activate_ability") && researchAdmission && scenario.equals("card-family")) {
                if(!requestOwner(request))throw new IllegalArgumentException("wrong player");
                if(!request.has("abilityId") || !request.get("abilityId").isJsonPrimitive() || !request.getAsJsonPrimitive("abilityId").isNumber() || !request.get("abilityId").getAsString().matches("[1-9][0-9]{0,8}"))throw new IllegalArgumentException("Activation requires an exact positive integer ability identity");
                Card selected=null;int id=request.get("forgeId").getAsInt();
                for(Card c:fullHumanChoices?game.getCardsInGame():local.getCardsIn(ZoneType.Battlefield))if(c.getId()==id)selected=c;
                Card chosenCard=selected;
                SpellAbility activation=chosenCard==null?null:probeAction(chosenCard,"activate",()->activatedAbility(chosenCard,request.get("abilityId").getAsInt()));
                if(activation==null)reason="Forge rejected unavailable supported activation";
                else if(fullHumanChoices){
                    targetCancelled=false;humanPaymentCancelled=false;boolean played=forge.game.player.PlaySpellAbility.playSpellAbility(local.getController(),local,activation);
                    boolean canceled=targetCancelled || humanPaymentCancelled;
                    accepted=played || canceled;reason=played?"Forge human activation completed":humanPaymentCancelled?"Controller canceled pending activation during payment":canceled?"Controller canceled pending activation before payment":"Forge human activation canceled or rejected";
                }
                else if(!selectHumanTargets(activation)){accepted=targetCancelled;reason=targetCancelled?"Controller canceled pending activation before payment":"Target selection ended without activation";}
                else if(ComputerUtil.playStack(activation,local,game)){game.getPhaseHandler().setPriority(local);accepted=true;reason="Forge paid activation cost and placed supported ability on stack";}
                else reason="Forge could not pay activation cost";
            }
            // Present choices only after Forge's own pre-priority SBA/trigger routine.
            // mainLoopStep normally calls this on its next iteration, before consulting a controller.
            if(accepted && !op.equals("snapshot") && !game.isGameOver())priorityChecks.invoke(game.getPhaseHandler());
        }catch(Exception ex){reason=ex.toString();}
        response.addProperty("accepted",accepted);response.addProperty("reason",reason);response.add("state",JSON.toJsonTree(snapshot(accepted && deferActionOffers(request))));return response;
    }
    public static void main(String[] args) {
        // FModel installs its own uncaught handler. Catch owner-thread failures
        // explicitly so an invalid startup cannot leave AWT helpers alive.
        try { run(args); }
        catch(Throwable error){
            error.printStackTrace();
            try{
                String reason=unsupportedDecision.isEmpty()?error.toString():unsupportedDecision;
                if(ipc!=null)write(ipc.resolve("engine-error.json"),Map.of("session",SESSION,"reason",reason,"recoverable",false));
            }catch(Throwable reportingError){reportingError.printStackTrace();}
            System.exit(1);
        }
    }
    /** Research worker entrypoint; each call must use a fresh bridge classloader. */
    public static void runResearchCase(String[] args) throws Exception {
        JsonObject manifest=JsonParser.parseString(Files.readString(Path.of(args[0]).getParent().resolve("native-lab/bridge-card-manifest.json"))).getAsJsonObject();
        JsonObject fixture=JsonParser.parseString(Files.readString(Path.of(args[1]).resolve("scenario.json"))).getAsJsonObject();
        if(!manifest.has("researchOnly") || !manifest.get("researchOnly").getAsBoolean() || !fixture.get("scenario").getAsString().equals("card-family"))throw new IllegalArgumentException("Warm reuse supports research-only card-family fixtures");
        if(FModel.getMagicDb()==null)throw new IllegalStateException("Research worker did not initialize the shared database");
        warmResearch=true;run(args);
    }
    static void run(String[] args) throws Exception {
        try{runGame(args);}finally{if(requestWakeup!=null){requestWakeup.close();requestWakeup=null;}}
    }
    // Forge 2.0.17 snapshot 2026-12-25 gives SLD 2914 an extra keyword.
    // Only reconcile this single pinned script with its corrected offline presentation.
    static void reconcileEmperor(Path runtime, JsonObject manifest) throws IOException, java.security.NoSuchAlgorithmException {
        String name="Padishah Emperor Shaddam IV";
        JsonObject admission=manifest.getAsJsonObject("cards").getAsJsonObject(name);
        if(admission==null || !admission.has("paperOnly") || !admission.get("paperOnly").getAsBoolean())return;
        String script="upcoming/padishah_emperor_shaddam_iv.txt";
        String sha="e7b08f5562d51d134ebdd704d049c8d9661ea66299040fba9361cbbf095fe6e7";
        if(!sha.equals(admission.get("forgeScriptSha256").getAsString()) || !script.equals(admission.get("forgeScript").getAsString()))return;
        if(!admission.get("admitted").getAsBoolean() || admission.get("grpId").getAsInt()!=2000301 ||
                !"[2100733]".equals(admission.getAsJsonArray("abilityIds").toString()))return;
        var db=FModel.getMagicDb().getCommonCards();
        var paper=Objects.requireNonNull(db.getCard(name),name);
        var before=paper.getRules();
        if(!before.hasKeyword("Trample"))return; // Reused research worker already corrected.
        if(!name.equals(before.getName()) || db.getAllCards(name).stream().noneMatch(p->"SLD".equals(p.getEdition()) && "2914".equals(p.getCollectorNumber())))
            throw new IllegalArgumentException("Missing SLD 2914 source printing");
        byte[] bytes;
        try(var archive=new java.util.zip.ZipFile(runtime.resolve("res/cardsfolder/cardsfolder.zip").toFile());
            var input=archive.getInputStream(Objects.requireNonNull(archive.getEntry(script),script))){
            bytes=input.readNBytes(8192);
        }
        if(!sha.equals(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))))
            throw new IllegalArgumentException("Changed SLD 2914 source script");
        var lines=new ArrayList<>(new String(bytes,java.nio.charset.StandardCharsets.UTF_8).lines().toList());
        if(Collections.frequency(lines,"K:Trample")!=1)throw new IllegalArgumentException("Changed SLD 2914 keyword");
        lines.remove("K:Trample");
        var corrected=forge.card.CardRules.fromScript(lines);
        if(!name.equals(corrected.getName()) || corrected.hasKeyword("Trample") || !corrected.getOracleText().equals(before.getOracleText()))
            throw new IllegalStateException("Unexpected SLD 2914 rule change");
        db.getEditor().putCard(corrected);
        if(db.getCard(name).getRules().hasKeyword("Trample"))
            throw new IllegalStateException("SLD 2914 rule refresh failed");
    }
    static void runGame(String[] args) throws Exception {
        // GuiDesktop initializes AWT helpers. An uncaught owner-thread failure
        // must not leave those helpers alive masquerading as a healthy backend.
        Thread.setDefaultUncaughtExceptionHandler((thread,error)->{error.printStackTrace();System.exit(1);});
        final Path runtime=Path.of(args[0]).toAbsolutePath();ipc=Path.of(args[1]).toAbsolutePath();
        JsonObject manifest=JsonParser.parseString(Files.readString(runtime.getParent().resolve("native-lab/bridge-card-manifest.json"))).getAsJsonObject();
        if(manifest.get("schema").getAsInt()!=1)throw new IllegalArgumentException("Unsupported generated card manifest");
        loadAdmission(manifest);
        researchAdmission=manifest.has("researchOnly") && manifest.get("researchOnly").getAsBoolean() || manifest.has("experimentalAdmission") && manifest.get("experimentalAdmission").getAsBoolean();
        fullHumanChoices=researchAdmission && manifest.has("fullHumanChoices") && manifest.get("fullHumanChoices").getAsBoolean();
        autoOrderTriggers=true;
        autoChooseReplacementEffects=false;
        if(Files.exists(ipc.resolve("scenario.json"))){JsonObject config=JsonParser.parseString(Files.readString(ipc.resolve("scenario.json"))).getAsJsonObject();fixtureConfig=config;scenario=config.get("scenario").getAsString();if(config.has("localDeck"))localDeck=config.getAsJsonObject("localDeck");if(config.has("opponentDeck"))opponentDeck=config.getAsJsonObject("opponentDeck");if(config.has("opponentDecks"))podOpponentDecks=config.getAsJsonArray("opponentDecks");if(config.has("randomSeed"))randomSeed=config.get("randomSeed").getAsLong();if(config.has("startingPlayerPolicy"))startingPlayerPolicy=config.get("startingPlayerPolicy").getAsString();}
        applyTurnPreferences(fixtureConfig);
        if(scenario.equals("card-family") && (!manifest.has("researchOnly") || !manifest.get("researchOnly").getAsBoolean()))throw new IllegalArgumentException("Card-family fixtures require an explicit research-only manifest");
        if(fixtureConfig!=null && (fixtureConfig.has("fixtureAttacker") || fixtureConfig.has("fixtureBlockers")) && (!Set.of("attack-double-blocked","defend").contains(scenario) || !manifest.has("researchOnly") || !manifest.get("researchOnly").getAsBoolean()))throw new IllegalArgumentException("Combat fixture overrides require an explicit research-only combat scenario");
        if(fixtureConfig!=null && fixtureConfig.has("fixtureOpponentBattlefield") && !scenario.equals("card-family"))throw new IllegalArgumentException("Research opponent overrides require the card-family scenario");
        if(fixtureConfig!=null && Set.of("fixtureBattlefield","fixtureBattlefieldReady","fixtureGraveyard","fixtureOpponentGraveyard","fixtureLibrary","fixtureOpponentLibrary","fixtureCounters","fixtureOpponentSpell","fixtureOpponentLands","fixtureOpponentHand","fixtureOpponentSpellPlan","fixtureLocalLife","fixtureCommander").stream().anyMatch(fixtureConfig::has) && (!scenario.equals("card-family") || !manifest.has("researchOnly") || !manifest.get("researchOnly").getAsBoolean()))throw new IllegalArgumentException("Initial zone fixtures require an explicit research-only card-family scenario");
        if(fixtureConfig!=null && fixtureConfig.has("fixtureBattlefieldReady") && (!fixtureConfig.get("fixtureBattlefieldReady").isJsonPrimitive() || !fixtureConfig.getAsJsonPrimitive("fixtureBattlefieldReady").isBoolean()))throw new IllegalArgumentException("Initial ready-state fixture must be boolean");
        if(fixtureConfig!=null && (fixtureConfig.has("fixtureActiveSeat") || fixtureConfig.has("fixtureOpponentPolicy"))){
            if(!researchAdmission || !scenario.equals("card-family"))throw new IllegalArgumentException("Starting turn policy requires the research card-family scenario");
            if(fixtureConfig.has("fixtureActiveSeat") && (!fixtureConfig.get("fixtureActiveSeat").isJsonPrimitive() || !fixtureConfig.getAsJsonPrimitive("fixtureActiveSeat").isNumber() || !Set.of("1","2").contains(fixtureConfig.get("fixtureActiveSeat").getAsString())))throw new IllegalArgumentException("Initial active seat must be 1 or 2");
            if(fixtureConfig.has("fixtureOpponentPolicy")){
                String policy=fixtureConfig.get("fixtureOpponentPolicy").getAsString();if(!Set.of("passive","attack-all","block-all").contains(policy))throw new IllegalArgumentException("Unknown research opponent policy");researchOpponentAttackAll=policy.equals("attack-all");researchOpponentBlockAll=policy.equals("block-all");
            }
        }
        zombieHorde=scenario.equals("zombie-horde");horde=zombieHorde?new HordeRules():null;
        if(fixtureConfig!=null && fixtureConfig.has("hordeFixturePool") &&
           (!zombieHorde || !manifest.has("researchOnly") || !manifest.get("researchOnly").getAsBoolean()))
            throw new IllegalArgumentException("Horde pool fixtures require an explicitly research-only Horde runtime");
        multiplayer=scenario.equals("commander-human-duel");arenaBrawl=scenario.equals("brawl-duel");tenPlayerPod=scenario.equals("commander-ten-pod");commanderPod=scenario.equals("commander-pod") || tenPlayerPod;podSize=tenPlayerPod?10:4;commanderMode=multiplayer || scenario.equals("commander-duel") || commanderPod || zombieHorde && localDeck!=null && localDeck.has("commander");
        if(!Set.of("coin-toss","local-first").contains(startingPlayerPolicy))throw new IllegalArgumentException("Unknown starting-player policy");
        if(!Set.of("zombie-horde","starter","attack-open","attack-multi","attack-blocked","defend","duel","mixed-duel","opening-duel","spell-duel","trigger-duel","trigger-orator","trigger-orator-double","hare-chain","blue-duel","blue-bounce","blue-wrong-color","custom-duel","brawl-duel","commander-duel","commander-human-duel","commander-pod","commander-ten-pod","card-family","counter-ready","counter-ready-white","counter-ready-idle","defend-arrow","lethal-win","defend-lethal","discard","vanilla-costs","defend-ox","attack-swift","attack-double-blocked","draw-ready","draw-wrong-color").contains(scenario))throw new IllegalArgumentException("Unsupported scenario: "+scenario);
        if(zombieHorde){validateDeck(localDeck);if(opponentDeck!=null)throw new IllegalArgumentException("Horde opponent is generated by its fixed Arena-only pool");}
        else if(scenario.equals("custom-duel") || commanderGame()){validateDeck(localDeck);if(opponentDeck==null)opponentDeck=localDeck.deepCopy();validateDeck(opponentDeck);if(commanderGame()){String format=commanderMode?"commander-40":"arena-brawl";if(!localDeck.has("format") || !opponentDeck.has("format") || !format.equals(localDeck.get("format").getAsString()) || !format.equals(opponentDeck.get("format").getAsString()))throw new IllegalArgumentException("Commander queue and both deck policies must match");}else if(localDeck.has("format") || opponentDeck.has("format"))throw new IllegalArgumentException("Commander decks require their matching scenario");}
        else if(localDeck!=null || opponentDeck!=null)throw new IllegalArgumentException("Imported decks require custom-duel");
        if(commanderPod){
            if(podOpponentDecks==null){podOpponentDecks=new JsonArray();for(int i=0;i<podSize-1;i++)podOpponentDecks.add(opponentDeck.deepCopy());}
            if(podOpponentDecks.size()!=podSize-1)throw new IllegalArgumentException("Commander pod requires "+(podSize-1)+" opponent decks");
            for(JsonElement item:podOpponentDecks){if(!item.isJsonObject())throw new IllegalArgumentException("Pod opponent deck must be an object");validateDeck(item.getAsJsonObject());if(!"commander-40".equals(item.getAsJsonObject().get("format").getAsString()))throw new IllegalArgumentException("Every pod deck must use Commander policy");}
        }else if(podOpponentDecks!=null)throw new IllegalArgumentException("Multiple opponent decks require Commander pod mode");
        Files.createDirectories(ipc.resolve("requests"));Files.createDirectories(ipc.resolve("responses"));
        requestWakeup=new RequestWakeup(ipc.resolve("requests"));
        if(!warmResearch){
            GuiBase.setInterface(new GuiDesktop(){@Override public String getAssetsDir(){return runtime.toString()+File.separator;}});
            FModel.initialize(null,null);
        }
        reconcileEmperor(runtime,manifest);
        Set<String> sourceNames=new LinkedHashSet<>(ADMITTED_CARDS);sourceNames.addAll(BRAWL_COMMANDERS);
        for(String name:sourceNames){var paper=Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name),"Source card missing: "+name);int mask=0;for(String symbol:COLOR_IDENTITIES.get(name))mask|=switch(symbol){case "W"->1;case "U"->2;case "B"->4;case "R"->8;case "G"->16;default->throw new IllegalArgumentException("Unsupported identity");};if(mask!=paper.getRules().getColorIdentity().getColor())throw new IllegalArgumentException("Source color identity differs from admission metadata: "+name);}
        forge.util.MyRandom.setRandom(randomSeed!=null?new CoinRandom(randomSeed):new CoinSecureRandom());
        GameRules rules=new GameRules(GameType.Constructed);rules.setPlayForAnte(false);
        if(commanderGame())rules.setAppliedVariants(EnumSet.of(commanderMode?GameType.Commander:GameType.Brawl));
        if(normalGame())rules.setGamesPerMatch(1);
        List<RegisteredPlayer> players=new ArrayList<>();
        for(int playerIndex=0;playerIndex<(commanderPod?podSize:2);playerIndex++){
            String name=playerIndex==0?"Local Player":commanderPod?"Bot "+playerIndex:zombieHorde?"Zombie Horde (cards left)":"Opponent";
            Deck deck=new Deck("Local vanilla practice deck");
            if(zombieHorde && !players.isEmpty())deck=horde.deck();
            else if(scenario.equals("custom-duel") || commanderGame() || zombieHorde){
                JsonObject imported=players.isEmpty()?localDeck:commanderPod?podOpponentDecks.get(players.size()-1).getAsJsonObject():opponentDeck;
                for(JsonElement item:imported.getAsJsonArray("cards")){JsonObject entry=item.getAsJsonObject();String cardName=entry.get("name").getAsString();deck.getMain().add(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(cardName),"Forge card missing: "+cardName),entry.get("count").getAsInt());}
                if(commanderGame())deck.getOrCreate(DeckSection.Commander).add(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(imported.getAsJsonObject("commander").get("name").getAsString())),1);
            }else if(normalGame()){
                String[] names=scenario.equals("blue-duel")?new String[]{"Plains","Island","Savannah Lions","Yoked Ox","Oreskos Swiftclaw","Divine Arrow","Impassioned Orator","Unsummon"}:scenario.equals("trigger-duel")?new String[]{"Plains","Savannah Lions","Yoked Ox","Oreskos Swiftclaw","Divine Arrow","Impassioned Orator"}:scenario.equals("spell-duel")?new String[]{"Plains","Savannah Lions","Yoked Ox","Oreskos Swiftclaw","Divine Arrow"}:new String[]{"Plains","Savannah Lions","Yoked Ox","Oreskos Swiftclaw"};
                for(String cardName:names){int count=scenario.equals("blue-duel")?(cardName.equals("Plains") || cardName.equals("Island")?12:6):cardName.equals("Plains")?24:scenario.equals("trigger-duel")?(cardName.equals("Yoked Ox") || cardName.equals("Divine Arrow")?6:8):scenario.equals("spell-duel")?9:12;deck.getMain().add(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(cardName)),count);}
            }
            RegisteredPlayer registered=commanderGame() && !(zombieHorde && !players.isEmpty())?RegisteredPlayer.forVariants(commanderPod?podSize:2,EnumSet.of(commanderMode?GameType.Commander:GameType.Brawl),deck,Collections.emptyList(),false,Collections.emptyList(),new forge.deck.CardPool()):new RegisteredPlayer(deck);
            if(zombieHorde){registered.setStartingLife(players.isEmpty()?HordeRules.SURVIVOR_STARTING_LIFE:20);if(!players.isEmpty())registered.setStartingHand(0);}
            players.add(registered.setPlayer(new LocalSeat(name,multiplayer || players.isEmpty())));
        }
        Match match=new Match(rules,players,"Arena local practice");
        game=new PresentedGame(players,rules,match);seatPlayers.clear();seatPlayers.addAll(game.getPlayers());local=seatPlayers.get(0);opponent=seatPlayers.get(1);
        priorityChecks=game.getPhaseHandler().getClass().getDeclaredMethod("checkStateBasedEffects");priorityChecks.setAccessible(true);
        game.subscribeToEvents(new EventRecorder());
        if(normalGame()){
            StaticData.instance().setMulliganRule(MulliganDefs.MulliganRule.London);
            StaticData.instance().setFilteredHandsEnabled(false);
            currentRequest=new JsonObject();currentRequest.addProperty("id","startup");
            try(PrintWriter log=new PrintWriter(Files.newBufferedWriter(ipc.resolve("engine-journal.jsonl")))){
                journal=log;
                try{match.startGame(game);}catch(StopRequested ex){System.exit(0);}
                finishLiveRequests();publishState();
                journal.println(new Gson().toJson(Map.of("event","normal-game-finished","state",snapshot())));journal.flush();
            }
        }
        if(!normalGame()){
        game.setAge(GameStage.Play);
        for(Player p:game.getPlayers())p.setLife(20,null);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1,local,false,1);
        game.getPhaseHandler().setPriority(local);game.getPhaseHandler().onStackResolved();
        PaperCard printing=Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Plains"));
        for(int i=0;i<2;i++){Card c=Card.fromPaperCard(printing,local);local.getZone(ZoneType.Hand).add(c);}
        Card lion=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Savannah Lions")),local);local.getZone(ZoneType.Hand).add(lion);
        if(!scenario.equals("starter") && !aiDuel() && !scenario.equals("discard") && !scenario.equals("vanilla-costs")){
            Card ready=Card.fromPaperCard(lion.getPaperCard(),local);local.getZone(ZoneType.Battlefield).add(ready);ready.setSickness(false);
            if(scenario.equals("attack-multi"))for(int i=0;i<2;i++){Card extra=Card.fromPaperCard(lion.getPaperCard(),local);local.getZone(ZoneType.Battlefield).add(extra);extra.setSickness(false);}
            if(scenario.contains("blocked") || scenario.startsWith("defend")){
                Card enemy=Card.fromPaperCard(lion.getPaperCard(),opponent);opponent.getZone(ZoneType.Battlefield).add(enemy);enemy.setSickness(false);
                if(scenario.startsWith("defend")){game.getPhaseHandler().devModeSet(PhaseType.MAIN1,opponent,false,2);game.getPhaseHandler().setPriority(local);}
            }
        }
        for(Player p:game.getPlayers())for(int i=0;i<20;i++){Card c=Card.fromPaperCard(printing,p);p.getZone(ZoneType.Library).add(c);}
        if(aiDuel()){
            for(Player p:new Player[]{local,opponent}){
                // Initial fixture construction only; no gameplay zone changes are bypassed.
                p.getZone(ZoneType.Hand).removeAllCards(true);p.getZone(ZoneType.Library).removeAllCards(true);
                for(int i=0;i<6;i++){String name=i<3?"Plains":i==3 || !scenario.equals("mixed-duel")?"Savannah Lions":i==4?"Yoked Ox":"Oreskos Swiftclaw";Card c=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),p);p.getZone(ZoneType.Hand).add(c);}
                String[] sequence=scenario.equals("mixed-duel")?new String[]{"Plains","Savannah Lions","Plains","Oreskos Swiftclaw","Plains","Yoked Ox"}:new String[]{"Plains","Savannah Lions"};
                for(int i=0;i<24;i++){Card c=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(sequence[i%sequence.length])),p);p.getZone(ZoneType.Library).add(c);}
            }
        }
        if(scenario.equals("lethal-win"))opponent.setLife(2,null);
        if(scenario.equals("defend-lethal"))local.setLife(2,null);
        if(scenario.equals("discard"))for(int i=0;i<6;i++)local.getZone(ZoneType.Hand).add(Card.fromPaperCard(printing,local));
        if(scenario.equals("vanilla-costs")){
            local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(printing,local));
            for(String name:new String[]{"Yoked Ox","Oreskos Swiftclaw"})local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),local));
        }
        if(scenario.equals("defend-ox") || scenario.equals("attack-swift")){
            local.getZone(ZoneType.Battlefield).removeAllCards(true);
            String name=scenario.equals("defend-ox")?"Yoked Ox":"Oreskos Swiftclaw";
            Card ready=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),local);local.getZone(ZoneType.Battlefield).add(ready);ready.setSickness(false);
        }
        if(scenario.equals("defend-arrow")){
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Divine Arrow")),local));
            for(int i=0;i<2;i++)local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(printing,local));
            Card idle=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Yoked Ox")),opponent);opponent.getZone(ZoneType.Battlefield).add(idle);idle.setSickness(true);
        }
        if(scenario.equals("attack-double-blocked") || scenario.equals("defend") && fixtureConfig!=null && fixtureConfig.has("fixtureAttacker")){
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Battlefield).removeAllCards(true);opponent.getZone(ZoneType.Battlefield).removeAllCards(true);
            String attackName=fixtureConfig!=null && fixtureConfig.has("fixtureAttacker")?fixtureConfig.get("fixtureAttacker").getAsString():"Oreskos Swiftclaw";
            List<String> blockNames=new ArrayList<>(List.of("Savannah Lions","Yoked Ox"));
            if(fixtureConfig!=null && fixtureConfig.has("fixtureBlockers")){blockNames.clear();for(var name:fixtureConfig.getAsJsonArray("fixtureBlockers"))blockNames.add(name.getAsString());}
            if(!ADMITTED_CARDS.contains(attackName) || blockNames.size()!=2 || blockNames.stream().anyMatch(n->!ADMITTED_CARDS.contains(n)))throw new IllegalArgumentException("Combat fixture needs admitted source identities and two blockers");
            Player attackingPlayer=scenario.equals("defend")?opponent:local,defendingPlayer=scenario.equals("defend")?local:opponent;
            Card attacker=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(attackName)),attackingPlayer);attackingPlayer.getZone(ZoneType.Battlefield).add(attacker);attacker.setSickness(false);
            for(String name:blockNames){Card blocker=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),defendingPlayer);defendingPlayer.getZone(ZoneType.Battlefield).add(blocker);blocker.setSickness(false);}
        }
        if(scenario.equals("draw-ready") || scenario.equals("draw-wrong-color")){
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Battlefield).removeAllCards(true);local.getZone(ZoneType.Library).removeAllCards(true);opponent.getZone(ZoneType.Battlefield).removeAllCards(true);
            local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Quick Study")),local));
            for(int i=0;i<6;i++)local.getZone(ZoneType.Hand).add(Card.fromPaperCard(printing,local));
            for(String land:new String[]{"Plains","Plains",scenario.equals("draw-ready")?"Island":"Plains"})local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(land)),local));
            for(String name:new String[]{"Island","Savannah Lions"})local.getZone(ZoneType.Library).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),local));
        }
        if(scenario.startsWith("counter-ready")){
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Battlefield).removeAllCards(true);opponent.getZone(ZoneType.Hand).removeAllCards(true);opponent.getZone(ZoneType.Battlefield).removeAllCards(true);
            local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Essence Scatter")),local));
            for(String land:new String[]{"Plains",scenario.equals("counter-ready-white")?"Plains":"Island"})local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(land)),local));
            opponent.getZone(ZoneType.Hand).add(Card.fromPaperCard(lion.getPaperCard(),opponent));opponent.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(printing,opponent));
            Card idle=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Yoked Ox")),opponent);opponent.getZone(ZoneType.Battlefield).add(idle);idle.setSickness(false);
            game.getPhaseHandler().devModeSet(PhaseType.MAIN1,opponent,false,2);game.getPhaseHandler().setPriority(opponent);
            if(!scenario.equals("counter-ready-idle")){
                Card casting=opponent.getCardsIn(ZoneType.Hand).getFirst();SpellAbility spell=casting.getSpellAbilities().stream().filter(SpellAbility::isSpell).findFirst().orElseThrow();spell.setActivatingPlayer(opponent);
                if(!ComputerUtil.playStack(spell,opponent,game))throw new IllegalStateException("Counter fixture could not pay for its actual creature spell");
            }
            game.getPhaseHandler().setPriority(local);game.getPhaseHandler().onStackResolved();
        }
        if(scenario.equals("blue-bounce") || scenario.equals("blue-wrong-color")){
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Battlefield).removeAllCards(true);
            for(int i=0;i<2;i++)local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Unsummon")),local));
            for(String land:new String[]{"Plains",scenario.equals("blue-bounce")?"Island":"Plains",scenario.equals("blue-bounce")?"Island":"Plains","Plains"})local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(land)),local));
            Card friendly=Card.fromPaperCard(lion.getPaperCard(),local);local.getZone(ZoneType.Battlefield).add(friendly);friendly.setSickness(false);
            Card enemy=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Yoked Ox")),opponent);opponent.getZone(ZoneType.Battlefield).add(enemy);enemy.setSickness(false);
        }
        if(scenario.startsWith("trigger-orator")){
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Battlefield).removeAllCards(true);
            int count=scenario.equals("trigger-orator-double")?2:1;
            for(int i=0;i<count;i++)local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Impassioned Orator")),local));
            local.getZone(ZoneType.Hand).add(Card.fromPaperCard(lion.getPaperCard(),local));
            for(int i=0;i<count*2+1;i++)local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(printing,local));
        }
        }
        if(scenario.equals("hare-chain")){
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Battlefield).removeAllCards(true);
            for(int i=0;i<3;i++)local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Hare Apparent")),local));
            local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Unsummon")),local));
            for(int i=0;i<4;i++)local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Island")),local));
            for(int i=0;i<6;i++)local.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard("Plains")),local));
        }
        if(scenario.equals("card-family")){
            researchOpponentSpellPlan.clear();
            if(fixtureConfig.has("fixtureLocalLife")){int life=choiceInteger(fixtureConfig,"fixtureLocalLife");if(!fullHumanChoices || life<1 || life>200)throw new IllegalArgumentException("Research initial life must be within 1..200");local.setLife(life,null);}
            local.getZone(ZoneType.Hand).removeAllCards(true);local.getZone(ZoneType.Battlefield).removeAllCards(true);opponent.getZone(ZoneType.Battlefield).removeAllCards(true);
            JsonArray hand=fixtureConfig.getAsJsonArray("fixtureHand"),lands=fixtureConfig.getAsJsonArray("fixtureLands");
            if(hand==null || hand.size()>8 || lands==null || lands.size()>100)throw new IllegalArgumentException("Bounded fixture requires at most eight hand cards and 100 lands");
            for(var name:hand){String n=name.getAsString();if(!ADMITTED_CARDS.contains(n))throw new IllegalArgumentException("Fixture card is not in the research policy: "+n);local.getZone(ZoneType.Hand).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(n)),local));}
            for(var name:lands){String n=name.getAsString();if(!MANA_COLORS.containsKey(n))throw new IllegalArgumentException("Fixture land needs a bound native mana ability");Card c=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(n)),local);local.getZone(ZoneType.Battlefield).add(c);}
            if(fixtureConfig.has("fixtureCommander")){
                String name=fixtureConfig.get("fixtureCommander").getAsString();
                if(!fullHumanChoices || !BRAWL_COMMANDERS.contains(name))throw new IllegalArgumentException("Initial commander needs an admitted original commander identity");
                Card c=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),local);c.setCommander(true);local.addCommander(c);local.initCommanderColor(c);
                boolean inPlay=fixtureConfig.has("fixtureCommanderInPlay") && fixtureConfig.get("fixtureCommanderInPlay").getAsBoolean();
                local.getZone(inPlay?ZoneType.Battlefield:ZoneType.Command).add(c);if(inPlay && fixtureConfig.has("fixtureBattlefieldReady") && fixtureConfig.get("fixtureBattlefieldReady").getAsBoolean())c.setSickness(false);
            }
            for(String key:List.of("fixtureLibrary","fixtureOpponentLibrary"))if(fixtureConfig.has(key)){
                Player owner=key.equals("fixtureLibrary")?local:opponent;
                JsonArray names=fixtureConfig.getAsJsonArray(key);if(names.size()>100)throw new IllegalArgumentException("Initial library fixture is bounded to100 cards");
                List<Card> seeded=new ArrayList<>();for(JsonElement value:names){String name=value.getAsString();if(!ADMITTED_CARDS.contains(name))throw new IllegalArgumentException("Unmapped initial library card: "+name);seeded.add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),owner));}
                owner.getZone(ZoneType.Library).removeAllCards(true);for(Card card:seeded)owner.getZone(ZoneType.Library).add(card);
            }
            // Seed only the starting environment. Effects and zone changes after
            // this point must occur through normal Forge actions and rules.
            for(String key:List.of("fixtureBattlefield","fixtureGraveyard","fixtureOpponentGraveyard")){
                JsonArray names=fixtureConfig.getAsJsonArray(key);if(names==null)continue;
                if(names.size()>(key.equals("fixtureBattlefield")?8:40))throw new IllegalArgumentException("Initial zone fixture exceeds its research bound: "+key);
                Player owner=key.equals("fixtureOpponentGraveyard")?opponent:local;
                ZoneType zone=key.equals("fixtureBattlefield")?ZoneType.Battlefield:ZoneType.Graveyard;
                for(var value:names){String n=value.getAsString();if(!ADMITTED_CARDS.contains(n))throw new IllegalArgumentException("Unmapped initial research card: "+n);Card c=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(n)),owner);if(zone==ZoneType.Battlefield && !c.isCreature() && !fullHumanChoices)throw new IllegalArgumentException("Initial research battlefield override supports creatures only");owner.getZone(zone).add(c);if(zone==ZoneType.Battlefield && fixtureConfig.has("fixtureBattlefieldReady") && fixtureConfig.get("fixtureBattlefieldReady").getAsBoolean())c.setSickness(false);}
            }
            JsonArray enemies=fixtureConfig.getAsJsonArray("fixtureOpponentBattlefield");
            if(fixtureConfig.has("fixtureOpponentHand")){
                JsonElement raw=fixtureConfig.get("fixtureOpponentHand");if(!raw.isJsonArray() || raw.getAsJsonArray().size()>8)throw new IllegalArgumentException("Initial opponent hand fixture is bounded to eight cards");
                List<Card> cards=new ArrayList<>();for(JsonElement value:raw.getAsJsonArray()){
                    if(!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || !ADMITTED_CARDS.contains(value.getAsString()))throw new IllegalArgumentException("Unmapped initial opponent hand identity");
                    cards.add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(value.getAsString())),opponent));
                }
                opponent.getZone(ZoneType.Hand).removeAllCards(true);for(Card card:cards)opponent.getZone(ZoneType.Hand).add(card);
            }
            if(fixtureConfig.has("fixtureOpponentSpellPlan")){
                JsonArray plan=fixtureConfig.getAsJsonArray("fixtureOpponentSpellPlan");if(!fullHumanChoices || plan.size()>8)throw new IllegalArgumentException("Scripted opponent research plan must have at most eight spells");
                Map<String,Long> available=new HashMap<>();for(Card c:opponent.getCardsIn(ZoneType.Hand))available.merge(c.getName(),1L,Long::sum);
                for(JsonElement item:plan){String name=item.getAsString();if(available.getOrDefault(name,0L)<1)throw new IllegalArgumentException("Scripted opponent lacks an initial hand card: "+name);available.merge(name,-1L,Long::sum);researchOpponentSpellPlan.addLast(name);}
            }
            if(enemies!=null){
                if(enemies.size()>8)throw new IllegalArgumentException("Research opponent fixture is bounded to eight cards");
                for(var name:enemies){String n=name.getAsString();if(!ADMITTED_CARDS.contains(n))throw new IllegalArgumentException("Unmapped research opponent card");Card c=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(n)),opponent);opponent.getZone(ZoneType.Battlefield).add(c);c.setSickness(false);}
            }
            if(fixtureConfig.has("fixtureCounters")){
                JsonArray values=fixtureConfig.getAsJsonArray("fixtureCounters");if(values.size()>24)throw new IllegalArgumentException("Initial counter fixture is bounded to24 entries");
                Set<String> seeded=new HashSet<>();
                for(JsonElement raw:values){JsonObject value=raw.getAsJsonObject();choiceFields(value,"seat","cardName","occurrence","type","count");
                    int seat=choiceInteger(value,"seat"),occurrence=choiceInteger(value,"occurrence"),count=choiceInteger(value,"count");
                    if((seat!=1 && seat!=2) || occurrence<0 || count<1 || count>99)throw new IllegalArgumentException("Invalid initial counter fixture bounds");
                    CounterType type=CounterEnumType.valueOf(value.get("type").getAsString());Player owner=seat==1?local:opponent;
                    List<Card> targets=new ArrayList<>();for(Card card:owner.getCardsIn(ZoneType.Battlefield))if(card.getName().equals(value.get("cardName").getAsString()))targets.add(card);
                    if(occurrence>=targets.size())throw new IllegalArgumentException("Initial counter fixture has no matching permanent");Card target=targets.get(occurrence);
                    if(!seeded.add(target.getId()+":"+counterKey(type)))throw new IllegalArgumentException("Duplicate initial counter fixture");
                    target.setCounters(type,count);
                }
            }
            if(fixtureConfig.has("fixtureOpponentSpell")){
                String name=fixtureConfig.get("fixtureOpponentSpell").getAsString();if(!ADMITTED_CARDS.contains(name))throw new IllegalArgumentException("Unmapped initial opponent spell");
                JsonArray mana=fixtureConfig.getAsJsonArray("fixtureOpponentLands");if(mana==null || mana.size()>20)throw new IllegalArgumentException("Opponent spell needs bounded initial mana sources");
                for(JsonElement raw:mana){String land=raw.getAsString();if(!Set.of("Plains","Island","Swamp","Mountain","Forest").contains(land))throw new IllegalArgumentException("Opponent spell fixture supports basic mana only");opponent.getZone(ZoneType.Battlefield).add(Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(land)),opponent));}
                Card source=Card.fromPaperCard(Objects.requireNonNull(FModel.getMagicDb().getCommonCards().getCard(name)),opponent);opponent.getZone(ZoneType.Hand).add(source);
                SpellAbility spell=source.getSpellAbilities().stream().filter(SpellAbility::isSpell).findFirst().orElseThrow();spell.setActivatingPlayer(opponent);
                game.getPhaseHandler().devModeSet(PhaseType.MAIN1,opponent,false,2);game.getPhaseHandler().setPriority(opponent);
                if(fixtureConfig.has("fixtureOpponentTargets")){
                    JsonArray targets=fixtureConfig.getAsJsonArray("fixtureOpponentTargets");if(!spell.usesTargeting() || targets.size()>8)throw new IllegalArgumentException("Opponent target fixture needs a targeting spell and at most eight targets");
                    spell.resetTargets();
                    for(JsonElement raw:targets){
                        JsonObject target=raw.getAsJsonObject();choiceFields(target,"seat","cardName","occurrence");int seat=choiceInteger(target,"seat"),occurrence=choiceInteger(target,"occurrence");
                        if((seat!=1 && seat!=2) || occurrence<0)throw new IllegalArgumentException("Invalid opponent target fixture selection");
                        List<Card> candidates=new ArrayList<>();for(Card c:(seat==1?local:opponent).getCardsIn(ZoneType.Battlefield))if(c.getName().equals(target.get("cardName").getAsString()))candidates.add(c);
                        if(occurrence>=candidates.size() || !spell.canTarget(candidates.get(occurrence)))throw new IllegalArgumentException("Opponent initial target violates original Forge restrictions");
                        spell.getTargets().add(candidates.get(occurrence));
                    }
                    if(!spell.isTargetNumberValid())throw new IllegalArgumentException("Opponent initial target count violates original Forge restrictions");
                }
                if(!ComputerUtil.playStack(spell,opponent,game))throw new IllegalArgumentException("Initial opponent spell could not really pay its cost");
                game.getPhaseHandler().setPriority(local);game.getPhaseHandler().onStackResolved();
            }
            if(fixtureConfig.has("fixtureActiveSeat") && fixtureConfig.get("fixtureActiveSeat").getAsInt()==2){game.getPhaseHandler().devModeSet(PhaseType.MAIN1,opponent,false,2);game.getPhaseHandler().setPriority(local);game.getPhaseHandler().onStackResolved();}
        }
        publishState();
        try(PrintWriter log=new PrintWriter(Files.newBufferedWriter(ipc.resolve("engine-journal.jsonl"),StandardOpenOption.CREATE,normalGame()?StandardOpenOption.APPEND:StandardOpenOption.TRUNCATE_EXISTING))) {
            journal=log;
            journal.println(new Gson().toJson(Map.of("event",normalGame()?"terminal-service-ready":"ready","state",snapshot())));journal.flush();
            while(!Files.exists(ipc.resolve("stop.request"))) {
                try(var paths=Files.list(ipc.resolve("requests"))) {
                    for(Path path:paths.filter(p->p.toString().endsWith(".json")).sorted().toList()) {
                        JsonObject request=JsonParser.parseString(Files.readString(path)).getAsJsonObject();
                        String id=request.get("id").getAsString();if(!id.matches("[a-zA-Z0-9_-]{1,80}"))throw new IllegalArgumentException("Invalid request ID");
                        JsonObject response=acceptedRequests.get(id);boolean fresh=response==null;
                        if(response!=null && !requestBodies.get(id).equals(request)) {
                            response=new JsonObject();response.addProperty("id",id);response.addProperty("session",SESSION);response.addProperty("accepted",false);response.addProperty("reason","request ID reused with different payload");response.add("state",JSON.toJsonTree(snapshot()));
                        }
                        if(response==null){currentRequest=request;response=handle(request);remember(request,response);
                            for(JsonObject submission:deferredSubmissions){boolean conceded=submission.get("op").getAsString().equals("concede") && game.isGameOver() && local.conceded();boolean accepted=conceded || response.get("accepted").getAsBoolean();remember(submission,response(submission,accepted,conceded?"Forge processed local concession":accepted?"Forge completed submitted declaration":response.get("reason").getAsString()));}
                            deferredSubmissions.clear();currentRequest=null;
                        } else write(ipc.resolve("responses").resolve(id+".json"),response);
                        publishState(fresh?response.get("state"):null);Files.delete(path);
                    }
                }
                requestWakeup.await(40);
            }
        }
        if(!warmResearch)System.exit(0);
    }
}
