package local.minifire.root;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * 冷启动输入只来自当前连接的真实使用/切枪/SDK/时间同步消息。
 * 不读游戏内存、不加载SDK、不复用抓包模板。时钟、几何和倍率仍有实验近似，不能宣称服务端通过。
 */
final class ColdStartState {
    static final int USE=0xef8d82d4, CHANGE=0xe19c71fe, ACE=0x250c1f3d, ACE_REQUEST=0x2b64a28c;
    static final class Use {long unique,index,clientTime,seen;boolean transformed;int special;}
    static final class Weapon {
        long unique,parts;int item,inventory,level,epic,master,extended,attributes,military;
        // 只在完整武器消息通过解析后填入；切枪、空武器和连接重置仍沿用原清理路径。
        String partText,partReject;private String cachedSummary;
        boolean color;String summary(){
            if(cachedSummary==null)cachedSummary="item="+item+" unique="+unique+" inventory="+inventory+" level="+level+" epic="+epic+" master="+master+" parts=0x"+Long.toHexString(parts)+" decodedParts={"+partText+"} extend="+extended+" attributes="+attributes+" military="+military;
            return cachedSummary;
        }
    }
    private final Map<Long,Use> uses=new HashMap<>();
    private final Map<Long,Weapon> weapons=new HashMap<>();
    // v0.10：两个用户真实连接的更新中位数为3004/3008ms。
    // 本地窗口覆盖一个约3秒更新周期和500ms余量；这不是服务端TTL证明。
    static final long SDK_FRESH_MS=3500;
    private byte[] sdk;private long sdkAt;
    String blockKind="无";
    private int lastTick=-1,stableTicks,tickRate;
    private long tickAt;
    private static final long NATIVE_CLOCK_MS=5000;
    private boolean nativeClock;private long nativeClockAt,nativeClient,nativeOffset;
    private long clockSamples,lastTickError;
    /** 与几何标定独立：腿部/负计数差也可以提供真实线格式中的时间样本。 */
    void observeNativeClock(DamageCodec.Attack a,long now) {
        if(!a.isUseAttack||a.damageType!=1||a.clientTime<=0||a.serverTime<=0||!Data2Codec.valid(a.data2))return;
        if(nativeClock&&a.clientTime<=nativeClient)return; // 晚到旧报告和重传不覆盖样本，也不续期。
        long tick=serverTime(now);
        lastTickError=tick<0?0:a.serverTime-tick;
        nativeOffset=a.serverTime-a.clientTime;nativeClient=a.clientTime;nativeClockAt=now;
        nativeClock=true;clockSamples++;
    }
    String clockDiagnostics(long now) {
        return "时钟[原生样本="+clockSamples+" 样本年龄="+(nativeClock?now-nativeClockAt:-1)+
            "ms server-client="+(nativeClock?nativeOffset:0)+"ms 最近原生减Tick估计="+lastTickError+"ms]";
    }
    long serverTime(long now,long clientTime) {
        // UseOnce.clientTime与原生报告clientTime同源。5秒内映射不依赖Android处理延迟，
        // 无新鲜原生样本仍回到原Tick估计，不把已有PCAP偏差硬编码为统一补偿。
        if(nativeClock&&now>=nativeClockAt&&now-nativeClockAt<=NATIVE_CLOCK_MS&&clientTime>=nativeClient) {
            long value=clientTime+nativeOffset;
            if(value>=0&&value<=0xffffffffL)return value;
        }
        return serverTime(now);
    }
    long sdkReports,sdkRequests,useReports,weaponReports,invalid;
    String detail="等待本局切枪、使用、Data2与Tick",lastWeapon="无",lastInputReject="无";
    void reset() {uses.clear();weapons.clear();sdk=null;sdkAt=0;lastTick=-1;stableTicks=tickRate=0;tickAt=0;sdkReports=sdkRequests=useReports=weaponReports=invalid=0;lastWeapon=lastInputReject="无";nativeClock=false;nativeClockAt=nativeClient=nativeOffset=clockSamples=lastTickError=0;blockKind="无";detail="新连接冷启动等待输入";}
    void observe(int hash,byte[] body,long now) {
        try {
            if(hash==USE) {Use u=use(body,now);uses.put(u.unique,u);useReports++;}
            else if(hash==CHANGE) {weapons.clear();uses.clear();Weapon w=weapon(body);weapons.put(w.unique,w);weaponReports++;lastWeapon=w.summary();detail="已读取当前武器 "+lastWeapon;}
            else if(hash==ACE) {byte[] data=ace(body);if(data!=null){sdk=data;sdkAt=now;sdkReports++;}}
        } catch(IllegalArgumentException e) {invalid++;lastInputReject="hash=0x"+Integer.toHexString(hash)+" length="+body.length+" reason="+e.getMessage()+" bytes="+hexPrefix(body);detail="冷启动字段拒绝："+lastInputReject;}
    }
    void nativeSdk(byte[] value,long now) {if(Data2Codec.valid(value)) {sdk=value.clone();sdkAt=now;}}
    // 新鲜度检查只读标量，不复制SDK。编码实际使用时仍返回独立副本，不暴露内部数组。
    boolean sdkFresh(long now) {return sdk!=null&&now>=sdkAt&&now-sdkAt<=SDK_FRESH_MS;}
    byte[] sdk(long now) {return sdkFresh(now)?sdk.clone():null;}
    /** 完整TimeSyncMessage为小端有符号Tick；以连续1秒周期的增量推断当前连接TickRate，不拿RTT绝对时间冒充它。 */
    void tick(byte[] body,long now) {
        if(body.length!=4)return;
        int t=UtpCodec.i32(body,0);if(t<0)return;
        if(lastTick>=0&&t>lastTick&&now>tickAt) {
            long dt=now-tickAt;int candidate=t-lastTick;
            if(dt>=800&&dt<=1200&&candidate>=10&&candidate<=120) {
                if(tickRate==candidate)stableTicks++;else {tickRate=candidate;stableTicks=1;}
            } else stableTicks=0;
        } else if(lastTick>=0)stableTicks=0;
        lastTick=t;tickAt=now;
    }
    long serverTime(long now) {
        if(stableTicks<2||tickRate==0||now<tickAt||now-tickAt>1500)return -1;
        // 网络本地ServerTime还有缓冲和慢速校正；这里是Tick外推估计，不标注为精确时钟。
        return (long)(lastTick*(1000.0/tickRate))+now-tickAt;
    }
    Use currentUse(long unique,long now) {Use u=uses.get(unique);return u!=null&&now>=u.seen&&now-u.seen<=200?u:null;}
    Weapon currentWeapon(long unique) {return weapons.get(unique);}
    /** 分类仅用于诊断，不改变原有准入条件（SDK期限的明确修改除外）。 */
    private String block(String kind,String reason) {blockKind=kind;return reason;}
    String ready(long unique,long now,Use u) {
        blockKind="无";
        Weapon w=weapons.get(unique);if(w==null)return block("武器","等待当前武器切枪资料 unique="+unique);
        if(w.inventory!=0&&w.inventory!=1&&w.inventory!=8)return block("配置","武器槽不支持："+w.summary());
        if(w.color)return block("配置","非空颜色暂不支持："+w.summary());
        // 0x9是全息镜唯一号，不是位掩码；仅放行配置和原生链确认无数值属性的瞄具。
        String partReject=w.partReject;
        if(partReject!=null)return block("配件",partReject+"："+w.summary());
        if(w.extended!=0)return block("配置","扩展武器未恢复："+w.summary());
        if(w.attributes!=0)return block("配置","属性倍率未恢复："+w.summary());
        GunCatalog.Gun g=GunCatalog.get(w.item,w.level);
        if(g==null||g.projectile!=0||g.bullets!=1)return block("配置","武器配置缺失或不是单弹丸即时枪械 item="+w.item+" level="+w.level);
        if(u==null||u.unique!=unique||now<u.seen||now-u.seen>200||u.transformed||u.special!=0||u.index<1)return block("Use","未取得紧随本枪的普通UseOnce，拒绝复用上一枪序号");
        if(!sdkFresh(now))return block("SDK","等待本局"+SDK_FRESH_MS+"ms内原生Data2（不需要真实命中）");
        if(serverTime(now,u.clientTime)<0)return block("Tick","等待稳定Tick同步，当前样本="+stableTicks);
        return null;
    }
    String status(long now) {return "冷启动[武器="+weaponReports+" 使用="+useReports+" 原生Data2="+sdkReports+" SDK年龄="+(sdk==null?-1:now-sdkAt)+"ms SDK期限="+SDK_FRESH_MS+"ms 请求更新="+sdkRequests+" TickRate="+tickRate+" 稳定="+stableTicks+" 拒绝="+invalid+"] "+detail+" 当前武器={"+lastWeapon+"} 最近输入拒绝={"+lastInputReject+"} "+clockDiagnostics(now);}
    static Use use(byte[] b,long now) {
        R r=new R(b);int f=r.n(1);if((f&128)!=0)throw new IllegalArgumentException("UseOnce flags");int[] widths={0,1,2,4};
        Use u=new Use();u.unique=r.u(widths[f&3]);u.index=r.u(widths[(f>>2)&3]);u.transformed=(f&16)!=0&&r.bool();
        float seconds=(f&32)!=0?r.f():0;u.special=(f&64)!=0?r.n(1):0;r.end();
        // 游戏先float乘1000再截断；用double乘会在少数边界错1毫秒。
        float ms=seconds*1000.0f;if(!Float.isFinite(ms)||ms<0||ms>0xffffffffL)throw new IllegalArgumentException("UseTime");
        u.clientTime=(long)ms;u.seen=now;return u;
    }
    static Weapon weapon(byte[] b) {
        R r=new R(b);r.n(2);Weapon w=new Weapon();w.item=r.n(4);w.inventory=r.n(2);w.unique=r.u(4);
        int f=r.n(1);if((f&128)!=0)throw new IllegalArgumentException("GunData flags");
        w.level=(f&1)!=0?r.n(1):0;w.master=(f&2)!=0?r.n(1):0;w.epic=(f&4)!=0?r.n(1):0;
        w.parts=(f&8)!=0?r.u(8):0;if((f&16)!=0)r.n(4);if((f&32)!=0)r.n(4);if((f&64)!=0)r.n(4);
        if(r.n(1)!=0)throw new IllegalArgumentException("非空颜色暂不支持");
        // NetUshortArray16的Count:u8；非空不猜后续属性布局，整个冷启动武器作废。
        w.attributes=r.n(1);if(w.attributes!=0)throw new IllegalArgumentException("非空武器属性暂不支持");
        int e=r.n(1);if((e&~1)!=0)throw new IllegalArgumentException("ExtendData flags");w.extended=(e&1)!=0?r.n(4):0;
        int military=r.n(1);w.military=military;if((military&~3)!=0)throw new IllegalArgumentException("Military flags");if((military&1)!=0)r.n(1);if((military&2)!=0)r.n(2);r.end();if(w.item<=0||w.unique<=0)throw new IllegalArgumentException("武器身份");
        // 仅在字段和尾部边界全部通过后计算，拒绝路径不会发布半初始化缓存。
        w.partReject=WeaponParts.rejection(w.parts);w.partText=WeaponParts.describe(w.parts);return w;
    }
    static byte[] ace(byte[] b) {
        R r=new R(b);int flags=r.n(1);if((flags&~15)!=0)throw new IllegalArgumentException("ACE flags");r.n(4);byte[] data=null;
        if((flags&12)!=0) {
            int count=r.n(2);if(count>128)throw new IllegalArgumentException("ACE count");
            for(int i=0;i<count;i++) {
                int type=r.n(4),length=r.n(4);if(length<0||length>65536)throw new IllegalArgumentException("ACE string length");
                byte[] text=r.take(length*2);
                if(type==2) {
                    byte[] candidate=Base64.getDecoder().decode(new String(text,StandardCharsets.UTF_16LE));
                    if(!Data2Codec.valid(candidate)||data!=null)throw new IllegalArgumentException("Data2格式/CRC/重复");data=candidate;
                }
            }
        }
        r.end();if(data!=null&&(flags&8)==0)throw new IllegalArgumentException("ACE未置hasTakeData2");return data;
    }
    private static String hexPrefix(byte[] b){StringBuilder out=new StringBuilder();for(int i=0;i<Math.min(b.length,96);i++)out.append(String.format(java.util.Locale.ROOT,"%02x",b[i]&255));return out.toString();}
    private static final class R {
        final byte[] b;int p;R(byte[] b){this.b=b;}
        byte[] take(int n){if(n<0||p>b.length-n)throw new IllegalArgumentException("short cold input");byte[] a=Arrays.copyOfRange(b,p,p+n);p+=n;return a;}
        long u(int n){byte[] a=take(n);long v=0;for(int i=0;i<n;i++)v|=(long)(a[i]&255)<<(8*i);return v;}
        int n(int n){return (int)u(n);}float f(){return Float.intBitsToFloat(n(4));}
        boolean bool(){int x=n(1);if(x>1)throw new IllegalArgumentException("bool");return x!=0;}
        void end(){if(p!=b.length)throw new IllegalArgumentException("cold trailing="+(b.length-p));}
    }
}