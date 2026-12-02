package local.minifire.root;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * NFQUEUE可靠流编辑器。结果按原序号切回，重传严格复用首次提交字节。
 * v0.11只允许完整射击批次短等本枪弹道；解析/自然报告映射只执行一次，
 * 唤醒只追加尚未完成的候选，不能重复推进SDK、伤害Index或标定计数。
 */
final class ReliableEditor {
    interface Transformer {
        byte[] transform(byte[] queue,long now,int maxLength);
        /** 0表示立即提交；正值为本批次允许的绝对等待截止时刻。 */
        default long deferUntil(long now) {return 0;}
        /** 已经观察/映射的批次只补候选，禁止再次调用transform。 */
        default byte[] resume(byte[] prepared,long now,int maxLength) {return prepared;}
    }
    static final class Result {
        final int id;final byte[] udp;final boolean drop;
        Result(int id,byte[] udp,boolean drop) {this.id=id;this.udp=udp;this.drop=drop;}
    }
    static final class Segment {
        int sequence,maxUdp;byte[] original,replacement;
        final List<Integer> ids=new ArrayList<>();
    }
    private final Map<Integer,Segment> waiting=new LinkedHashMap<>();
    private final LinkedHashMap<Integer,Segment> history=new LinkedHashMap<>();
    private final List<Segment> building=new ArrayList<>();
    private byte[] queue=new byte[0];
    private int next;private long waitSince;private int historyBytes;
    private boolean broken,edited;
    private byte[] prepared;private Transformer deferred;
    private int preparedLimit;private long deferredUntil,deferredAt;
    private final String direction;
    String state;
    long cachedRetransmits,completed,deferredBatches,earlyReleases,deadlineReleases,maxHeldMs;
    ReliableEditor() {this("出站");}
    ReliableEditor(String direction) {this.direction=direction;updateState();}
    boolean blocked() {return broken;}
    void reset() {
        waiting.clear();history.clear();building.clear();queue=new byte[0];next=0;waitSince=0;
        historyBytes=0;broken=false;edited=false;clearDeferral();
        cachedRetransmits=completed=deferredBatches=earlyReleases=deadlineReleases=maxHeldMs=0;updateState();
    }
    boolean hasPending() {return !waiting.isEmpty()||!building.isEmpty();}
    private void clearDeferral() {prepared=null;deferred=null;preparedLimit=0;deferredUntil=deferredAt=0;}
    private void updateState() {
        if(broken)return;
        state=direction+"可靠next="+next+" pending="+(waiting.size()+building.size())+" batches="+completed+
            " 重传复用="+cachedRetransmits+" 短等="+deferredBatches+" 提前释放="+earlyReleases+
            " 到期释放="+deadlineReleases+" 最长短等="+maxHeldMs+"ms"+(prepared==null?"":" 等待本枪弹道");
    }
    List<Result> feed(int id,byte[] udp,long now,int maxUdp,Transformer transformer) {
        List<Result> out=new ArrayList<>();
        if(broken) {out.add(new Result(id,null,edited));return out;}
        int seq=UtpCodec.u16(udp,15);byte[] data=Arrays.copyOfRange(udp,23,udp.length);
        if(completed==0&&history.isEmpty()&&!hasPending()&&next==0&&seq!=0) {
            broken=true;state="错过"+direction+"可靠序号0（首见="+seq+"）；本连接仅透传，请在工具启动后重新进入对局";
            out.add(new Result(id,null,false));return out;
        }
        Segment cached=history.get(seq);
        if(cached!=null) {
            if(!Arrays.equals(cached.original,data)) {out.add(new Result(id,null,edited));out.addAll(fail("同序号载荷冲突"));return out;}
            cachedRetransmits++;out.add(new Result(id,cached.replacement,false));updateState();return out;
        }
        Segment existing=waiting.get(seq);
        if(existing==null)for(Segment segment:building)if(segment.sequence==seq){existing=segment;break;}
        if(existing!=null) {
            if(!Arrays.equals(existing.original,data)) {out.add(new Result(id,null,edited));out.addAll(fail("待释放分段冲突"));return out;}
            // 首次分段仍留在内核，重传副本不能提前泄漏未提交字节。
            out.add(new Result(id,null,true));return out;
        }
        int ahead=(seq-next)&65535;
        if(ahead>=32768||ahead>512||waiting.size()+building.size()>=96) {out.add(new Result(id,null,edited));out.addAll(fail("缺号或窗口超限"));return out;}
        Segment s=new Segment();s.sequence=seq;s.original=data;s.maxUdp=maxUdp;s.ids.add(id);waiting.put(seq,s);
        if(waitSince==0)waitSince=now;
        // 前一批短等期间后续可靠段只排队，不重复处理业务，也不越过原可靠顺序。
        if(prepared==null)consume(now,transformer,out);
        updateState();return out;
    }
    private void consume(long now,Transformer transformer,List<Result> out) {
        while(prepared==null&&waiting.containsKey(next)) {
            Segment segment=waiting.remove(next);building.add(segment);next=(next+1)&65535;
            if(queue.length+segment.original.length>1024*1024) {out.addAll(fail("重组超限"));return;}
            byte[] append=Arrays.copyOf(queue,queue.length+segment.original.length);
            System.arraycopy(segment.original,0,append,queue.length,segment.original.length);queue=append;
            int pos=0;
            while(queue.length-pos>=4) {
                int n=UtpCodec.i32(queue,pos);
                if(n<2||n>1024*1024) {out.addAll(fail("可靠批次长度无效"));return;}
                if(queue.length-pos<4+n)break;
                pos+=4+n;
            }
            if(pos!=queue.length)continue;
            // 使用真正最后一段的MTU预算，不借用触发唤醒的弹道/入站包预算。
            Segment last=building.get(building.size()-1);
            int limit=queue.length+Math.max(0,last.maxUdp-23-last.original.length);
            byte[] rewritten=transformer.transform(queue,now,limit);
            if(rewritten.length>limit)throw new IllegalArgumentException("stream transform size");
            long until=transformer.deferUntil(now);
            if(until>now) {
                prepared=rewritten;deferred=transformer;preparedLimit=limit;deferredUntil=until;deferredAt=now;deferredBatches++;
                break;
            }
            commit(rewritten,now,out);
        }
    }
    /** 由每个真实网络事件及后端空闲定时事件调用，不需要下一枪。 */
    List<Result> resume(long now) {
        List<Result> out=new ArrayList<>();
        if(broken||prepared==null)return out;
        if(now<deferredUntil&&deferred.deferUntil(now)>now)return out;
        Transformer transformer=deferred;
        byte[] rewritten=transformer.resume(prepared,now,preparedLimit);
        if(rewritten.length>preparedLimit)throw new IllegalArgumentException("deferred stream transform size");
        long held=Math.max(0,now-deferredAt);maxHeldMs=Math.max(maxHeldMs,held);
        if(now>=deferredUntil)deadlineReleases++;else earlyReleases++;
        commit(rewritten,now,out);clearDeferral();
        consume(now,transformer,out);updateState();return out;
    }
    private void commit(byte[] rewritten,long now,List<Result> out) {
        int at=0;
        for(int i=0;i<building.size();i++) {
            Segment part=building.get(i);
            int n=i==building.size()-1?rewritten.length-at:Math.min(part.original.length,rewritten.length-at);
            part.replacement=Arrays.copyOfRange(rewritten,at,at+n);at+=n;
            if(!Arrays.equals(part.original,part.replacement))edited=true;
            for(int pending:part.ids)out.add(new Result(pending,part.replacement,false));
            part.ids.clear();Segment old=history.put(part.sequence,part);
            if(old!=null)historyBytes-=old.original.length+old.replacement.length;
            historyBytes+=part.original.length+part.replacement.length;
        }
        while(history.size()>4096||historyBytes>8*1024*1024) {
            Integer key=history.keySet().iterator().next();Segment old=history.remove(key);historyBytes-=old.original.length+old.replacement.length;
        }
        completed++;building.clear();queue=new byte[0];waitSince=waiting.isEmpty()?0:now;
    }
    List<Result> expire(long now) {
        List<Result> out=resume(now);
        if(waitSince!=0&&now-waitSince>2000)out.addAll(fail(direction+"可靠重组超过2秒，需停止工具并重进对局"));
        return out;
    }
    private List<Result> fail(String reason) {
        if(edited)throw new IllegalStateException(reason+"；已编辑可靠流必须停止并重进对局");
        List<Result> out=new ArrayList<>();broken=true;state=reason+"；未编辑会话回退透传";
        for(Segment s:building)for(int id:s.ids)out.add(new Result(id,null,edited));
        for(Segment s:waiting.values())for(int id:s.ids)out.add(new Result(id,null,edited));
        waiting.clear();building.clear();queue=new byte[0];waitSince=0;clearDeferral();return out;
    }
    static byte[] join(byte[] originalUdp,byte[] payload) {
        byte[] out=Arrays.copyOf(originalUdp,23+payload.length);System.arraycopy(payload,0,out,23,payload.length);return out;
    }
}
