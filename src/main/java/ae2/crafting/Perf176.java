package ae2.crafting;
import ae2.api.crafting.*;
import ae2.api.networking.*;
import ae2.api.networking.crafting.*;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraftforge.common.DimensionManager;

public final class Perf176 {
    static final Map<String,long[]> counters=new TreeMap<>();
    static final Map<IPatternDetails,Map<String,Integer>> patterns=new IdentityHashMap<>();
    static final Map<AEKey,Integer> alternatives=new HashMap<>();
    static final List<AEKey> keys=new ArrayList<>();
    static final List<IGrid> grids=new ArrayList<>();
    static final Queue<String> queue=new ArrayDeque<>();
    static Future<ICraftingPlan> future;
    static long start;
    static volatile boolean active;
    public static volatile boolean baseline, skipPrecheck, skipStandardMatch, skipWorkerCache;
    static volatile boolean cleanMode = Boolean.getBoolean("perf176.clean");
    static int tick;
    static KeyCounter stock, frozen, rich;
    static final Set<String> returns=new HashSet<>();
    static void dump(String label, KeyCounter data){
        var out=new StringBuilder();
        data.forEach((k,n)->out.append(label+"\t"+n+"\t"+k.toTag()+"\n"));
        log(out.toString());
    }
    static void fixture(IGrid grid){
        if(frozen==null){
            frozen=grid.getStorageService().getCachedInventory().copyPositive();
            try {
                var guard=Class.forName("github.formlessdragon.appcompat.bridge.circuitcard.CircuitCardRuntimeGuard");
                log("AC_HANDLES "+guard.getMethod("areAllAe2GtAddonPatternHandlesBoundForTesting").invoke(null));
                var baseline=Path.of("stock.tsv");
                if(Files.exists(baseline)){
                    frozen=new KeyCounter();
                    for(var row:Files.readAllLines(baseline)){
                        var f=row.split("\t",3);
                        var tag=net.minecraft.nbt.JsonToNBT.getTagFromJson(f[2]);
                        AEKey k=tag.hasKey("FluidName")?AEFluidKey.fromTag(tag):AEItemKey.fromTag(tag);
                        frozen.set(Objects.requireNonNull(k),Long.parseLong(f[1]));
                    }
                }
            }catch(Exception e){throw new IllegalStateException(e);}
            rich=new KeyCounter();
            var service=grid.getCraftingService();
            var set=service.getCraftables(k->true);
            for(var key:set)for(var pat:service.getCraftingFor(key)){
                log("PAT "+describe(pat));
                if(pat instanceof ae2.crafting.pattern.AECraftingPattern a)
                    log("RECIPE "+a.getRecipeId()+" "+a.getRecipe().getClass()+" substitute="+a.canSubstitute()+" "+a.getPrimaryOutput());
                for(var input:pat.getInputs()){
                    var k=input.possibleInputs()[0].what();
                    if(!set.contains(k))rich.set(k,1000000000L);
                }
            }
            dump("FROZEN",frozen);dump("RICH",rich);
        }
    }
    static String request;
    static synchronized void add(String s,long t){if(active){var a=counters.computeIfAbsent(s,k->new long[3]);a[2]=Math.max(a[2],t);a[0]++;a[1]+=t;}}
    static synchronized void addCount(String s,long n){if(active && n>0){var a=counters.computeIfAbsent(s,k->new long[3]);a[0]+=n;}}
    static synchronized boolean hit(String s,IPatternDetails p){if(active)patterns.computeIfAbsent(p,k->new TreeMap<>()).merge(s,1,Integer::sum);return false;}
    static synchronized void addHit(String s,IPatternDetails p,int delta){if(active && delta>0)patterns.computeIfAbsent(p,k->new TreeMap<>()).merge(s,delta,Integer::sum);}
    static String name(AEKey k){
        if(k instanceof AEItemKey i){var s=i.toStack();return i.getId()+"@"+s.getMetadata()+" "+s.getTranslationKey()+" "+s.getDisplayName()+" "+(s.hasTagCompound()?s.getTagCompound():"");}
        return k.toString();
    }
    static String describe(IPatternDetails p){
        StringJoiner j=new StringJoiner(" + ");
        for(var i:p.getInputs()){var s=i.possibleInputs()[0];j.add(name(s.what())+" x"+i.getMultiplier()*s.amount());}
        return p.getClass().getSimpleName()+" "+name(p.getPrimaryOutput().what())+" <- "+j;
    }
    static void log(String s){
        try{Files.writeString(Path.of("perf.tsv"),s+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);}catch(Exception e){throw new RuntimeException(e);}
    }
    static void configureArm(String arm){
        baseline = "A".equals(arm);
        skipPrecheck = "A".equals(arm) || "B".equals(arm);
        skipStandardMatch = "A".equals(arm) || "B".equals(arm) || "C".equals(arm);
        skipWorkerCache = "A".equals(arm) || "B".equals(arm) || "C".equals(arm);
    }
    public static void tick(IGrid[] all){
        if(!Boolean.getBoolean("perf176"))return;
        try{
            tick++;
            if(future!=null){
                if(!future.isDone()){
                    if(System.nanoTime()-start>240000000000L){log("TIMEOUT "+request);queue.clear();future.cancel(true);}
                    return;
                }
                active=false;
                addDone();
                return;
            }
            if(!queue.isEmpty()){
                request=queue.remove();
                var fields=request.split(" ");
                configureArm(fields.length>4 ? fields[4] : "D");
                int id=Integer.parseInt(fields[0]);
                var grid=grids.get(id);var node=grid.getPivot();
                log("BEGIN\t"+request+"\t"+name(keys.get(id)));
                fixture(grid);returns.clear();stock=fields[2].equals("rich")?rich:fields[2].equals("low")?new KeyCounter():frozen;counters.clear();patterns.clear();alternatives.clear();
                active=true;start=System.nanoTime();
                future=grid.getCraftingService().beginCraftingCalculation(node.getLevel(),new ICraftingSimulationRequester(){
                    public IActionSource getActionSource(){return IActionSource.empty();}
                    public IGridNode getGridNode(){return node;}
                },keys.get(id),Long.parseLong(fields[1]),CalculationStrategy.REPORT_MISSING_ITEMS);
                return;
            }
            if(tick%10!=0)return;
            var cmd=Path.of("cmd176");
            if(!Files.exists(cmd))return;
            var lines=Files.readAllLines(cmd);Files.delete(cmd);
            for(String line:lines){
                if(line.startsWith("load")){
                    var f=line.split(" ");int d=Integer.parseInt(f[1]);
                    if(DimensionManager.getWorld(d)==null)DimensionManager.initDimension(d);
                    var w=DimensionManager.getWorld(d);
                    for(int x=Integer.parseInt(f[2]);x<=Integer.parseInt(f[3]);x++)
                      for(int z=Integer.parseInt(f[4]);z<=Integer.parseInt(f[5]);z++)w.getChunk(x,z);
                    log("LOADED "+line);
                }else if(line.equals("list")){
                    keys.clear();grids.clear();var out=new StringBuilder();int g=0;
                    for(var grid:all){
                        var c=grid.getCraftingService();var set=c.getCraftables(k->true);
                        if(set.isEmpty())continue;
                        log("GRID "+(++g)+" "+set.size()+" "+grid.getPivot().getLevel().provider.getDimension());
                        for(var k:set){out.append(keys.size()+"\t"+g+"\t"+name(k)+"\n");keys.add(k);grids.add(grid);}
                    }
                    Files.writeString(Path.of("keys.tsv"),out);
                }else if(line.startsWith("show ")){
                    var id=Integer.parseInt(line.substring(5));
                    for(var p:grids.get(id).getCraftingService().getCraftingFor(keys.get(id)))log("SHOW "+id+" "+describe(p));
                }else if(!line.isBlank())queue.add(line);
            }
        }catch(Throwable e){active=false;future=null;log("ERROR "+e);e.printStackTrace();}
    }
    static void addDone() throws Exception{
        ICraftingPlan p;
        try {
            p=future.get();
        } catch (ExecutionException ex) {
            future=null;
            var cause=ex.getCause();
            log("FAILED\t"+request+"\t"+(cause==null?ex:cause.getClass().getSimpleName()+": "+cause.getMessage()));
            var out=new StringBuilder();
            counters.forEach((k,v)->out.append("TIME\t"+k+"\t"+v[0]+"\t"+v[1]+"\t"+v[2]+"\n"));
            patterns.forEach((k,v)->out.append("HIT\t"+v+"\t"+describe(k)+"\n"));
            log(out+"END\t"+request);
            return;
        }
        future=null;
        log("PLAN "+p.finalOutput()+" "+p.bytes()+" "+p.multiplePaths()+" "+p.intermediateFinalOutputAmount());
        dump("USED",p.usedItems());dump("MISSING",p.missingItems());dump("EMIT",p.emittedItems());
        p.patternTimes().forEach((k,n)->log("TASK "+n+" "+describe(k)+" -> "+k.getOutputs()));
        if(p instanceof CraftingPlan plan){
            if(plan.requiredItems()!=null)dump("REQUIRED",plan.requiredItems());
            dump("RESERVE",plan.recursiveReserveTargets());
            plan.inputAllocations().forEach((pat,bag)->dump("ALLOC "+pat.getPrimaryOutput().what().toTag(),bag));
            plan.remainderAllocations().forEach((pat,bag)->dump("REMAINDER "+pat.getPrimaryOutput().what().toTag(),bag));
            log("DISPATCH "+plan.dispatchOrder().size());
        }
        p.patternTimes().forEach((pat,n)->{
            for(var o:pat.getOutputs())log("PRODUCE "+pat.getPrimaryOutput().what().toTag()+" "+n+" "+o.amount()+" "+o.what().toTag());
        });
        returns.forEach(Perf176::log);
        log("RESULT\t"+request+"\t"+p.simulation()+"\t"+p.patternTimes().size()+"\t"+p.missingItems().size());
        var out=new StringBuilder();
        counters.forEach((k,v)->out.append("TIME\t"+k+"\t"+v[0]+"\t"+v[1]+"\t"+v[2]+"\n"));
        patterns.forEach((k,v)->out.append("HIT\t"+v+"\t"+describe(k)+"\n"));
        alternatives.forEach((k,v)->out.append("ALT\t"+v+"\t"+name(k)+"\n"));
        for(var k:p.patternTimes().keySet())if(k instanceof IAssemblerPattern)out.append("ASSEMBLER\t"+describe(k)+"\n");
        log(out+"END\t"+request);
    }
}
