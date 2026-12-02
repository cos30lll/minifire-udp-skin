package local.minifire.root;
import java.util.*;
/** 入站有限乱序重排与外观跨包提交；不等整批、不伪造ACK、不创建网络消息。 */
final class InboundSkinReorder {
    private static final int WINDOW=64,LIMIT=64;
    private static final long WAIT_MS=2500;
    private static final class Waiting {
        final int id;final byte[] udp;
        Waiting(int id,byte[] udp){this.id=id;this.udp=udp;}
    }
    private final InboundRequestStream stream;
    private final TreeMap<Integer,List<Waiting>> pending=new TreeMap<>();
    private final List<Waiting> spans=new ArrayList<>();
    private int count;private long since,held,released,timeouts,spanSince,spanHeld,spanReleased,spanTimeouts;
    private boolean enabled,failed;
    InboundSkinReorder(InboundRequestStream stream){this.stream=stream;}
    void configure(boolean enabled){this.enabled=enabled;}
    void reset(){pending.clear();spans.clear();count=0;since=held=released=timeouts=spanSince=spanHeld=spanReleased=spanTimeouts=0;failed=false;}
    boolean hasPending(){return count>0||!spans.isEmpty();}
    String status(){return "外观乱序等待="+count+" 累计暂存="+held+" 补齐释放="+released+" 超时="+timeouts+" 停止新编辑="+failed+" / 跨包等待="+spans.size()+" 累计="+spanHeld+" 释放="+spanReleased+" 超时="+spanTimeouts;}
    List<ReliableEditor.Result> feed(int id,byte[] udp,long now,ColdStartState cold,boolean ace){
        List<ReliableEditor.Result> out=new ArrayList<>();
        if(!enabled&&hasPending())abandon(out,"关闭外观，释放尚未提交包");
        int sequence=UtpCodec.u16(udp,15),ahead=(sequence-stream.nextSequence())&65535;
        if(failed||stream.blocked()||!enabled||ahead>=32768||ahead==0){
            accept(new Waiting(id,udp),out,now,cold,ace);
            drain(out,now,cold,ace);return out;
        }
        if(ahead>WINDOW||count+spans.size()>=LIMIT){
            abandon(out,"入站外观乱序窗口/包数超限");
            accept(new Waiting(id,udp),out,now,cold,ace);return out;
        }
        List<Waiting> list=pending.get(sequence);
        if(list==null){list=new ArrayList<>();pending.put(sequence,list);}
        list.add(new Waiting(id,udp));count++;held++;if(since==0)since=now;
        return out;
    }
    private void accept(Waiting item,List<ReliableEditor.Result> out,long now,ColdStartState cold,boolean ace){
        stream.feed(item.udp,cold,ace);
        if(failed||stream.blocked()||!enabled){
            if(!spans.isEmpty())abandon(out,"入站停止编辑，释放外观等待");
            out.add(new ReliableEditor.Result(item.id,stream.commit(item.udp),false));return;
        }
        if(stream.spanPending()){
            // 完整外观最多132字节，仅首段已覆盖外观正文时等待后继段；正常包立即放行。
            spans.add(item);spanHeld++;if(spanSince==0)spanSince=now;
            if(count+spans.size()>LIMIT)abandon(out,"入站外观跨包等待上限");
            return;
        }
        for(Waiting previous:spans){out.add(new ReliableEditor.Result(previous.id,stream.commit(previous.udp),false));spanReleased++;}
        spans.clear();spanSince=0;
        out.add(new ReliableEditor.Result(item.id,stream.commit(item.udp),false));
    }
    private void drain(List<ReliableEditor.Result> out,long now,ColdStartState cold,boolean ace){
        while(!pending.isEmpty()){
            List<Waiting> list=pending.remove(stream.nextSequence());if(list==null)break;
            count-=list.size();
            for(Waiting item:list){released++;accept(item,out,now,cold,ace);}
        }
        if(count==0)since=0;
    }
    List<ReliableEditor.Result> expire(long now){
        List<ReliableEditor.Result> out=new ArrayList<>();
        if(count>0&&since>0&&now-since>=WAIT_MS){timeouts++;abandon(out,"入站外观乱序等待超时，原包放行");}
        else if(!spans.isEmpty()&&spanSince>0&&now-spanSince>=WAIT_MS){spanTimeouts++;abandon(out,"入站外观跨包等待超时，未提交段原包放行");}
        return out;
    }
    private void abandon(List<ReliableEditor.Result> out,String reason){
        // 对尚未提交的整个段回退，不放出半个FixedString；已提交重传字节仍保持一致。
        stream.abandonNewEditing(reason);failed=true;
        for(Waiting item:spans)out.add(new ReliableEditor.Result(item.id,stream.commit(item.udp),false));
        spans.clear();spanSince=0;
        for(List<Waiting> list:pending.values())for(Waiting item:list)out.add(new ReliableEditor.Result(item.id,null,false));
        pending.clear();count=0;since=0;
    }
}
