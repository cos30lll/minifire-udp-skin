package local.minifire.root;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * 仅旁路观察可靠管线，绝不改写/重排真实网络报文，不自己发送ACK。
 * 从序号0开始重组；遇到缺号就等待，超限清除观察状态，不猜消息边界。
 */
final class ReliableObserver {
    interface BatchSink {void batch(byte[] bytes,long now);}
    private final Map<Integer,byte[]> waiting=new HashMap<>();
    private byte[] queue=new byte[0];
    private int next;
    private boolean broken;
    long batches;
    String state="等待可靠序号0";
    void reset() {waiting.clear();queue=new byte[0];next=0;broken=false;batches=0;state="等待可靠序号0";}
    void feed(int sequence,byte[] payload,long now,BatchSink sink) {
        if(broken) return;
        // 缺失连接开头就无法恢复完整队伍表。明确报告失同步，不缓冲几百个
        // 后续包，也不把未知生死/队伍默认为可选目标。入站报文始终透传。
        if(next==0&&batches==0&&waiting.isEmpty()&&sequence!=0) {
            breakStream("错过入站可靠序号0（首见="+sequence+"）；请在工具启动后重新进入对局");return;
        }
        int ahead=(sequence-next)&65535;
        if(ahead>=32768) return;
        if(ahead>512 || waiting.size()>=512) {breakStream("可靠观察缺号/缓冲超限，需重进对局");return;}
        byte[] previous=waiting.get(sequence);
        if(previous!=null && !Arrays.equals(previous,payload)) {breakStream("可靠序号内容冲突");return;}
        waiting.put(sequence,payload);
        while(waiting.containsKey(next)) {
            byte[] data=waiting.remove(next);
            if(queue.length+data.length>2*1024*1024) {breakStream("可靠观察长度超限");return;}
            byte[] append=Arrays.copyOf(queue,queue.length+data.length);
            System.arraycopy(data,0,append,queue.length,data.length);queue=append;
            next=(next+1)&65535;
            int used=0;
            while(queue.length-used>=4) {
                int length=UtpCodec.i32(queue,used);
                if(length<2 || length>1024*1024) {breakStream("可靠观察长度错误");return;}
                if(queue.length-used<4+length) break;
                sink.batch(Arrays.copyOfRange(queue,used+4,used+4+length),now);
                used+=4+length;batches++;
            }
            if(used!=0) queue=Arrays.copyOfRange(queue,used,queue.length);
            state="可靠观察next="+next+" pending="+waiting.size()+" batches="+batches;
        }
    }
    boolean blocked() {return broken;}
    boolean healthy() {return !broken && next!=0 && waiting.isEmpty() && queue.length==0;}
    private void breakStream(String reason) {broken=true;waiting.clear();queue=new byte[0];state=reason;}
}