package local.minifire.root;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

/**
 * 已确认的AttackDamageInfo服务端广播只读观察器，不请求额外报文，不改变游戏状态。
 * 广播不携带客户端Index/UniqueInfo，只有在3秒内现有发送记录中出现唯一的完整几何签名
 * 才作“对应广播”记录；无广播/重复签名均不能推断服务端拒绝或实际血量变化。
 * “发送记录”登记于候选构造或原生Index映射阶段，不是内核发送成功回执。
 */
final class ServerDamageTrace {
    static final int BROADCAST=0xbc899ad4;
    private static final long WINDOW_MS=3000;
    private static final class Sent {
        final DamageCodec.Attack attack;final long now;final boolean candidate;
        Sent(DamageCodec.Attack a,long now,boolean c){attack=a;this.now=now;candidate=c;}
    }
    private final List<Sent> pending=new ArrayList<>();
    long candidateSent,nativeSent,broadcasts,candidateEcho,nativeEcho,positiveCandidateEcho;
    long zeroCandidateEcho,unmatched,ambiguous,unsupported,unobservedCandidate;
    private String last="无";
    void reset(){pending.clear();candidateSent=nativeSent=broadcasts=candidateEcho=nativeEcho=positiveCandidateEcho=zeroCandidateEcho=unmatched=ambiguous=unsupported=unobservedCandidate=0;last="无";}
    private void expire(long now) {
        Iterator<Sent> it=pending.iterator();
        while(it.hasNext()) {Sent s=it.next();if(now<s.now||now-s.now>WINDOW_MS){if(s.candidate)unobservedCandidate++;it.remove();}}
    }
    void sent(DamageCodec.Attack a,long now,boolean candidate) {
        expire(now);
        if(pending.size()>=256){Sent old=pending.remove(0);if(old.candidate)unobservedCandidate++;}
        pending.add(new Sent(a,now,candidate));if(candidate)candidateSent++;else nativeSent++;
    }
    private static boolean same(DamageCodec.Attack a,DamageCodec.Attack b) {
        // server广播剥离了UniqueInfo，不能假造逐枪唯一ID；重复几何必须另行记为歧义。
        return a.attacker==b.attacker&&a.victim==b.victim&&a.item==b.item&&a.part==b.part&&
            a.hitPartIndex==b.hitPartIndex&&Float.floatToIntBits(a.value)==Float.floatToIntBits(b.value)&&
            a.fire!=null&&a.hit!=null&&Arrays.equals(a.fire,b.fire)&&Arrays.equals(a.hit,b.hit);
    }
    void observe(byte[] body,int self,long now) {
        DamageCodec.Attack result;
        try {result=DamageCodec.readServer(body);}catch(IllegalArgumentException e){unsupported++;last="广播格式未覆盖："+e.getMessage();return;}
        if(self<=0||result.attacker!=self)return;
        expire(now);broadcasts++;
        Sent match=null;int count=0;
        for(Sent s:pending)if(same(s.attack,result)){match=s;count++;}
        if(count!=1) {
            if(count==0)unmatched++;else {
                ambiguous++;
                // 无逐枪ID时不能挑一个宣称成功；移除这组歧义，防止下次误归因。
                pending.removeIf(s->same(s.attack,result));
            }
            last="本端广播 victim="+result.victim+" final="+result.finalDamage+" 签名候选数="+count;
            return;
        }
        pending.remove(match);
        if(match.candidate){candidateEcho++;if(result.finalDamage>0)positiveCandidateEcho++;else zeroCandidateEcho++;}else nativeEcho++;
        last=(match.candidate?"候选对应广播":"原生对应广播")+" shoot="+match.attack.shoot+" use="+match.attack.use+
            " victim="+result.victim+" reported="+result.value+" final="+result.finalDamage+
            " res="+result.attackRes+" dead="+result.resultDead+" delay="+(now-match.now)+"ms";
    }
    String diagnostics(long now) {
        expire(now);
        return "服务端结果观察[候选发送记录="+candidateSent+" 原生发送记录="+nativeSent+
            " 本端广播="+broadcasts+" 候选对应="+candidateEcho+" 其中final正值="+positiveCandidateEcho+
            " final零值="+zeroCandidateEcho+" 原生对应="+nativeEcho+" 未匹配="+unmatched+
            " 歧义="+ambiguous+" 格式未覆盖="+unsupported+" 候选到期未观察="+unobservedCandidate+
            " 最近={"+last+"}]";
    }
}