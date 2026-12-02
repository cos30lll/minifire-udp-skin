package local.minifire.root;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** NFQUEUE多判决入口。保留v0.16-head出站行为；入站新增独立的等长人物外观替换。 */
public final class PacketEngine {
    // 队列0项表示继续延迟判决；原始包仍由内核持有，不阻塞下一网络事件。
    public static final class Decision {
        public final int id;public final byte[] packet;public final boolean drop;
        Decision(int id,byte[] packet,boolean drop) {this.id=id;this.packet=packet;this.drop=drop;}
    }
    private static final class Flow {
        final long serial;final UtpCodec codec=new UtpCodec();long seen;boolean discovered;
        Flow(long serial,long time) {this.serial=serial;seen=time;}
    }
    private static final class Pending {byte[] ip;Flow flow;int header;}
    private final Map<Integer,Pending> pending=new HashMap<>();
    private final LinkedHashMap<String,Flow> flows=new LinkedHashMap<>();
    private long serial;private Flow selected;
    public volatile UtpCodec codec=new UtpCodec();
    public volatile boolean rewriteAllowed=true;
    public volatile boolean headAim=true;
    private boolean skinEnabled,skinAll;
    private int skinPreset=50200005;
    private String skinParts="50000001,50000047,50000048,50000049,50000050,50000051";
    public synchronized void setSkin(boolean enabled,boolean all,int preset,String parts){
        skinEnabled=enabled;skinAll=all;skinPreset=preset;skinParts=parts;
        codec.setSkin(enabled,all,preset,parts);
        for(Flow f:flows.values())f.codec.setSkin(enabled,all,preset,parts);
    }
    public volatile String endpoint="等待自动识别战斗UDP";
    public final AtomicLong outgoing=new AtomicLong(),incoming=new AtomicLong(),changed=new AtomicLong(),skipped=new AtomicLong(),dropped=new AtomicLong();
    public synchronized List<Decision> process(int id,byte[] ip,boolean out,long now) {
        List<Decision> results=new ArrayList<>();
        for(Flow f:flows.values())resolve(f,f.codec.expireReliable(now),results);
        if(out)outgoing.incrementAndGet();else incoming.incrementAndGet();
        if(ip.length<28||(ip[0]&0xf0)!=0x40||(ip[9]&255)!=17) {skipped.incrementAndGet();results.add(new Decision(id,null,false));return results;}
        int header=(ip[0]&15)*4,total=u16(ip,2);
        if(header<20||total!=ip.length||total<header+8||(u16(ip,6)&0x3fff)!=0) {skipped.incrementAndGet();results.add(new Decision(id,null,false));return results;}
        int udpLength=u16(ip,header+4);
        if(udpLength<8||total!=header+udpLength) {skipped.incrementAndGet();results.add(new Decision(id,null,false));return results;}
        String local=address(ip,out?12:16)+":"+u16(ip,header+(out?0:2));
        String remote=address(ip,out?16:12)+":"+u16(ip,header+(out?2:0));
        String key=local+">"+remote;Flow flow=flows.get(key);
        if(flow==null) {
            Iterator<Map.Entry<String,Flow>> it=flows.entrySet().iterator();
            while(it.hasNext()) {Flow f=it.next().getValue();if(now-f.seen>300000&&!f.codec.pendingReliable()) {if(selected==f)clearSelected();it.remove();}}
            if(flows.size()>=128) {skipped.incrementAndGet();results.add(new Decision(id,null,false));return results;}
            flow=new Flow(++serial,now);flow.codec.setHeadAim(headAim);flow.codec.setSkin(skinEnabled,skinAll,skinPreset,skinParts);flows.put(key,flow);
        }
        flow.seen=now;flow.codec.rewriteEnabled=flow==selected&&rewriteAllowed;
        byte[] payload=Arrays.copyOfRange(ip,header+8,total);
        // 先运行只读状态机，识别token变更、坐标、队伍与生死。
        flow.codec.process(payload,out,now);
        // 当前弹道先进入只读状态，再唤醒留在内核中的原可靠射击包；不向弹道管线塞可靠消息。
        resolve(flow,flow.codec.resumeReliable(now),results);
        if(!flow.discovered&&(flow.codec.coordinates.get()>0||!flow.codec.identities().isEmpty())) {
            flow.discovered=true;
            if(selected==null||flow.serial>=selected.serial) {if(selected!=null)selected.codec.rewriteEnabled=false;selected=flow;codec=flow.codec;endpoint=remote;codec.rewriteEnabled=rewriteAllowed;}
        }
        if(payload.length<23||payload[0]!=4||payload[1]!=2||payload[10]!=3||UtpCodec.u16(payload,11)!=0) {results.add(new Decision(id,null,false));return results;}
        if(pending.size()>=128)throw new IllegalStateException("NFQUEUE待判决超过128，停止会话");
        Pending item=new Pending();item.ip=ip;item.header=header;item.flow=flow;pending.put(id,item);
        // 关闭编辑开关后也继续执行旧序号重传映射，避免回退旧载荷。
        resolve(flow,flow.codec.reliablePacket(id,payload,out,now,Math.max(payload.length,1400-header-8)),results);
        return results;
    }
    /** 原生后端仅在存在待判决包且空闲时发本地IPC定时帧，网络零流量时也能到期释放。 */
    public synchronized List<Decision> tick(long now) {
        List<Decision> out=new ArrayList<>();
        for(Flow f:flows.values())resolve(f,f.codec.expireReliable(now),out);
        return out;
    }
    private void resolve(Flow flow,List<ReliableEditor.Result> releases,List<Decision> out) {
        for(ReliableEditor.Result r:releases) {
            Pending p=pending.remove(r.id);if(p==null||p.flow!=flow)throw new IllegalStateException("未知NFQUEUE判决ID");
            if(r.drop) {dropped.incrementAndGet();out.add(new Decision(r.id,null,true));continue;}
            byte[] replacement=null;
            if(r.udp!=null) {
                byte[] original=Arrays.copyOfRange(p.ip,p.header+8,p.ip.length),next=ReliableEditor.join(original,r.udp);
                if(!Arrays.equals(original,next)) {replacement=replace(p.ip,p.header,next);changed.incrementAndGet();}
            }
            out.add(new Decision(r.id,replacement,false));
        }
    }
    /** 完整重算IPv4与UDP校验和；容量不满足时终止，不在提交状态后回退旧载荷。 */
    private static byte[] replace(byte[] ip,int header,byte[] payload) {
        int size=header+8+payload.length;
        if(size>65500||size>ip.length&&size>1400)throw new IllegalStateException("MTU budget mismatch");
        byte[] out=Arrays.copyOf(ip,size);System.arraycopy(payload,0,out,header+8,payload.length);
        put16(out,2,size);put16(out,header+4,payload.length+8);put16(out,10,0);put16(out,10,checksum(out,0,header,0));put16(out,header+6,0);
        int pseudo=17+payload.length+8;for(int at=12;at<20;at+=2)pseudo+=u16(out,at);
        int v=checksum(out,header,payload.length+8,pseudo);put16(out,header+6,v==0?65535:v);return out;
    }
    private void clearSelected() {selected.codec.rewriteEnabled=false;selected=null;endpoint="旧战斗连接已过期，等待新连接";}
    public synchronized void setRewrite(boolean enabled) {if(!enabled)for(Flow f:flows.values())f.codec.cancelPendingShots();rewriteAllowed=enabled;if(selected!=null)selected.codec.rewriteEnabled=enabled;}
    /** UI与后端串行切换部位；不重建连接，不回退已经维护的伤害/可靠序号。 */
    public synchronized void setHeadAim(boolean enabled) {
        headAim=enabled;codec.setHeadAim(enabled);
        for(Flow f:flows.values())f.codec.setHeadAim(enabled);
    }
    private static String address(byte[] b,int at) {return (b[at]&255)+"."+(b[at+1]&255)+"."+(b[at+2]&255)+"."+(b[at+3]&255);}
    private static int u16(byte[] b,int at) {return ((b[at]&255)<<8)|(b[at+1]&255);}
    private static void put16(byte[] b,int at,int n) {b[at]=(byte)(n>>>8);b[at+1]=(byte)n;}
    private static int checksum(byte[] b,int offset,int size,int initial) {long sum=initial;int end=offset+size;for(int at=offset;at<end;at+=2)sum+=((b[at]&255)<<8)|(at+1<end?(b[at+1]&255):0);while((sum>>>16)!=0)sum=(sum&65535)+(sum>>>16);return (int)(~sum)&65535;}
}