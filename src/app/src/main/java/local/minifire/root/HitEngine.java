package local.minifire.root;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 空枪候选生成器：先收集一个完整可靠队列，再按射击键关联原生命中。
 * 支持旧版真实标定及独立冷启动输入路径，绝不带入旧PCAP模板。
 * SDK附加数据原样保留，使用当前连接3500ms内真实快照；新增期限段是否被服务器接受待实测。
 * 这是受限实验，不代表任意武器、任意SDK状态或实际扣血已经实现。
 */
final class HitEngine implements ReliableEditor.Transformer {
    // 仅短等当前完整批次的新射击，不把旧枪/缺SDK当作扣包理由。
    // 25ms为本地调度期限，不承诺Java/内核被挂起时墙钟仍绝对小于25ms。
    static final long AIM_HOLD_MS=25;
    private final List<Shot> batchShots=new ArrayList<>();
    private long batchDeadline;private boolean batchCandidate;
    @Override public long deferUntil(long now) {
        if(!owner.rewriteEnabled||batchCandidate||batchDeadline==0||now>=batchDeadline)return 0;
        boolean waiting=false;
        for(Shot s:batchShots) {
            if(s.done||s.injected||s.nativeSeen)continue;
            if(s.aim==null)s.aim=owner.claimAim(s.now,now,s.id,s.aimFloor,s.aimCeiling);
            if(s.aim==null)waiting=true;
        }
        return waiting?batchDeadline:0;
    }
    @Override public byte[] resume(byte[] prepared,long now,int maximum) {
        // 不能再次observe已处理的Shoot/Use/Data2，也不能二次映射自然伤害Index。
        byte[] result=batchCandidate?prepared:appendCandidates(parse(prepared),prepared,now,maximum);
        batchShots.clear();batchDeadline=0;return result;
    }
    private static final int SHOOT=0xfb287da3, CHANGE=0xe19c71fe;
    private final UtpCodec owner;
    private final Map<Long,Calibration> calibrations=new HashMap<>();
    // 同连接、同武器的原生HeadCore单独缓存，避免后续身体命中覆盖爆头模板。
    // 仍要求同目标及2秒新鲜度；不把身体模板改字段伪装成头部模板。
    private final Map<Long,Calibration> headCalibrations=new HashMap<>();
    private final Map<String,Shot> shots=new HashMap<>();
    private final Map<Long,Long> nativeIndices=new HashMap<>();
    private long nextIndex;
    long nativeReports,missingCandidates,redirected,lateSuppressed,unsupported,coldCandidates;
    String state="等待本局武器/使用/SDK输入，自然命中不再转移目标";
    private long learned,rejected,aimWait,aimExpired;
    private String lastLearn="无",lastReject="无";
    private long genuinePreserved,candidateShots,noTarget,noUse,coldBlocked,templateExpired;
    // 旧日志的“弹道过期”实际包含所有未完成射击，不能据此认定弹道丢失。
    // v0.10终态按本枪最后等待原因互斥计数；等待计数不再每重试重复累加。
    private long expiredNoAim,expiredSdk,expiredTarget,expiredOther,targetRecovered,sdkBlockedShots,mtuWaits;
    private long emittedDelayTotal,emittedDelayMax,expiredNative;
    private String lastExpired="无";
    String outcomeDiagnostics() {
        return "本枪终态[超时无弹道="+expiredNoAim+" SDK="+expiredSdk+" 目标="+expiredTarget+
            " 其他="+expiredOther+" 原生命中="+expiredNative+" 目标等待恢复="+targetRecovered+
            " SDK等待枪数="+sdkBlockedShots+" MTU等待枪数="+mtuWaits+
            " 构造延迟均值="+(missingCandidates==0?0:emittedDelayTotal/missingCandidates)+
            "ms 最大="+emittedDelayMax+"ms 最近超时={"+lastExpired+"}]";
    }
    private void expireShot(Shot s,long now) {
        s.done=true;
        // 已自然命中的枪不需要实验候选，不能把它报成一次候选失败。
        if(s.nativeSeen){expiredNative++;return;}
        aimExpired++;
        if(s.aim==null)expiredNoAim++;
        else if("SDK".equals(s.waitKind))expiredSdk++;
        else if("目标".equals(s.waitKind))expiredTarget++;
        else expiredOther++;
        lastExpired="shoot="+s.index+" age="+(now-s.now)+"ms reason="+(s.aim==null?"未关联本枪弹道":s.waitKind);
    }
    String diagnostics() {return "候选部位="+(owner.headAim?"HeadCore(0)/爆头":"原模式(身体冷启动/原部位模板)")+" 准星等待="+aimWait+" 弹道过期="+aimExpired+" 自然命中保留="+genuinePreserved+" 可见射击="+candidateShots+" 无目标="+noTarget+" 无本枪Use="+noUse+" 冷启动阻断="+coldBlocked+" 模板过期="+templateExpired+" 冷启动候选="+coldCandidates+" "+outcomeDiagnostics()+" "+state+" 标定成功="+learned+" 拒绝="+rejected+" 最近标定="+lastLearn+" 最近拒绝="+lastReject;}
    private void reject(DamageCodec.Attack a,String reason) {
        rejected++;lastReject="unique="+a.unique+" shoot="+a.shoot+" part="+a.part+"："+reason;
        state="已看到原生命中但未完成标定："+reason;
    }
    private static final class Message {
        int type,hash,id,namedOffset;byte[] body,namedPrefix;
        DamageCodec.Report report;
        Message(int type,byte[] body) {
            this.type=type;this.body=body;
            if(type==7&&body.length>=7&&(body[0]==1||body[0]==2)) {
                namedOffset=body[0]==1?2:1;if(body.length<namedOffset+6)throw new IllegalArgumentException("named short");
                id=UtpCodec.u16(body,namedOffset);hash=UtpCodec.i32(body,namedOffset+2);
                namedPrefix=Arrays.copyOf(body,namedOffset+6);
            }
        }
        byte[] business() {return Arrays.copyOfRange(body,namedOffset+6,body.length);}
        void business(int newHash,byte[] payload) {
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] p=namedPrefix.clone();
            for(int i=0;i<4;i++)p[namedOffset+2+i]=(byte)(newHash>>>(8*i));
            out.write(p,0,p.length);out.write(payload,0,payload.length);body=out.toByteArray();hash=newHash;
        }
    }
    private static final class Batch {final List<Message> messages=new ArrayList<>();}
    private static final class Shot {String key;long unique,index,now,aimFloor;long aimCeiling=Long.MAX_VALUE;int id;byte[] prefix;UtpCodec.Player target,self;boolean nativeSeen,injected,done;ColdStartState.Use use;UtpCodec.Aim aim;String waitKind="弹道";boolean sawAimWait,sawTargetWait,sawColdWait,sawUseWait,sawSdkWait,sawMtuWait;}
    private static final class Calibration {
        DamageCodec.Attack attack;long now;float[] muzzleDelta;float hitHeight;
        int victim;float maxDistance=100;
    }
    HitEngine(UtpCodec owner) {this.owner=owner;}
    void reset() {batchShots.clear();batchDeadline=0;batchCandidate=false;calibrations.clear();headCalibrations.clear();shots.clear();nativeIndices.clear();nextIndex=0;nativeReports=missingCandidates=redirected=lateSuppressed=unsupported=coldCandidates=0;genuinePreserved=candidateShots=noTarget=noUse=coldBlocked=templateExpired=0;learned=rejected=aimWait=aimExpired=0;lastLearn=lastReject=lastExpired="无";expiredNoAim=expiredSdk=expiredTarget=expiredOther=targetRecovered=sdkBlockedShots=mtuWaits=emittedDelayTotal=emittedDelayMax=expiredNative=0;state="新会话等待冷启动输入或有效命中标定";}
    @Override public byte[] transform(byte[] queue,long now,int maximum) {
        batchShots.clear();batchDeadline=0;batchCandidate=false;
        // 完整解析后再改写；异常不得留下半个批次。只对本端可靠NamedMessage操作。
        List<Batch> batches=parse(queue);Map<Long,Shot> awaitingUse=new HashMap<>();
        // 同一完整批次里Shoot先于UseOnce，但伤害保存的是自增前的UseIndex。
        // 先按原始顺序只读收集切枪/Use/Data2，不需要先命中；不拿上次射击Use猜当前。
        for(Batch b:batches)for(Message m:b.messages)if(m.namedPrefix!=null&&m.id==owner.selfId)
            owner.cold.observe(m.hash,m.business(),now);
        for(Batch b:batches)for(Message m:b.messages) {
            if(m.namedPrefix==null)continue;
            if(m.hash==SHOOT) {
                long[] s=shot(m.business());
                if(m.id!=owner.selfId||s[2]!=1)continue;
                String key=key(s[0],s[1]);Shot existing=shots.get(key);
                if(existing!=null)continue;
                // 下一枪到达时封闭上一枪的弹道序号窗口；丢弹道不借用下一枪。
                for(Shot previous:shots.values())if(previous.id==m.id&&previous.aimCeiling==Long.MAX_VALUE)previous.aimCeiling=owner.aimFloor();
                Shot item=new Shot();item.key=key;item.unique=s[0];item.index=s[1];item.id=m.id;item.now=now;item.aimFloor=owner.aimFloor();item.prefix=m.namedPrefix.clone();
                item.self=owner.selfSnapshot();item.target=null; // 本枪弹道通常稍后到达，不用上一枪或身体朝向先选敌。
                shots.put(key,item);awaitingUse.put(item.unique,item);candidateShots++;
                batchShots.add(item);batchDeadline=now+AIM_HOLD_MS;
            } else if(m.hash==ColdStartState.USE&&m.id==owner.selfId) {
                try {ColdStartState.Use use=ColdStartState.use(m.business(),now);Shot s=awaitingUse.remove(use.unique);if(s!=null)s.use=use;}
                catch(IllegalArgumentException ignored) { /* 具体解析拒绝已由cold.observe记录，不复用上一枪。 */ }
            } else if(m.hash==CHANGE&&m.id==owner.selfId) {
                // 切武器时先取消未完成标定，不把同一unique的旧外观/配件资料沿用。
                calibrations.clear();headCalibrations.clear();cancelPendingShots();state="收到切武器消息，旧标定失效；改用当前武器冷启动输入";
            } else if(m.hash==DamageCodec.SINGLE||m.hash==DamageCodec.SET) {
                try {m.report=DamageCodec.read(m.business(),m.hash);}
                catch(IllegalArgumentException e) {unsupported++;state="伤害格式暂不支持："+e.getMessage();if(nextIndex!=0)throw e;continue;}
                for(DamageCodec.Attack a:m.report.attacks) {
                    if(a.attacker!=owner.selfId||m.report.source!=owner.selfId)continue;
                    Shot s=shots.get(key(a.unique,a.shoot));if(s!=null)s.nativeSeen=true;
                    nativeReports++;owner.cold.nativeSdk(a.data2,now);owner.cold.observeNativeClock(a,now);
                    String reason=a.unusableReason();
                    if(reason==null)learn(a,now);else reject(a,reason);
                }
            }
        }
        // 先处理真实报告，保持伤害序号全局单调。重复业务条目复用首次映射，不能再分配。
        for(Batch b:batches) {
            Iterator<Message> it=b.messages.iterator();
            while(it.hasNext()) {
                Message m=it.next();if(m.report==null)continue;
                List<byte[]> attacks=new ArrayList<>();
                for(DamageCodec.Attack a:m.report.attacks) {
                    if(a.attacker!=owner.selfId||m.report.source!=owner.selfId) {attacks.add(a.raw);continue;}
                    Shot s=shots.get(key(a.unique,a.shoot));
                    // 即便先发了实验候选，也不再把晚到的合法自然伤害丢掉。
                    if(s!=null&&s.injected)lateSuppressed++;
                    genuinePreserved++;
                    boolean firstNative=!nativeIndices.containsKey(a.index);long mapped=index(a.index);
                    // 自然命中只为既有实验插入维护Index单调，不再改目标/部位/几何/伤害。
                    attacks.add(a.remap(mapped));if(firstNative)owner.serverDamage.sent(a,now,false);
                }
                if(attacks.isEmpty()) {it.remove();continue;}
                if(!m.report.set&&attacks.size()!=1)throw new IllegalArgumentException("single attack mismatch");
                m.business(m.hash,m.report.encode(attacks));
            }
        }
        byte[] baseline=encode(batches);
        return appendCandidates(batches,baseline,now,maximum);
    }
    /** 分离一次性观察与可恢复追加，短等唤醒不重放已处理业务。 */
    private byte[] appendCandidates(List<Batch> batches,byte[] queue,long now,int maximum) {
        byte[] baseline=queue;
        // 同批次已有自然命中则不补；晚到自然报告保留，实验候选的服务器去重仍待确认。
        // 每次重组最多补一条；容量不足/数据过期原样保留射击，不改变可靠序号。
        // 新枪完整可靠批次可短等25ms；之后仍只允许在原200ms枪窗口内处理，不借下一枪方向。
        // 只取旧批次尚未完成的射击；自然伤害已到达的射击不再补候选。
        List<Shot> candidates=new ArrayList<>(shots.values());
        candidates.sort((a,b)->a.now!=b.now?Long.compare(a.now,b.now):Long.compare(a.index,b.index));
        for(Shot s:candidates) {
            if(s.done||s.injected)continue;
            if(!owner.rewriteEnabled){s.done=true;continue;}
            if(now<s.now||now-s.now>UtpCodec.SHOT_AIM_MS){expireShot(s,now);continue;}
            if(s.aim==null)s.aim=owner.claimAim(s.now,now,s.id,s.aimFloor,s.aimCeiling);
            // 自然命中的弹道也按原射击顺序消费，不能被后一枪的候选借用。
            if(s.nativeSeen){if(s.aim!=null)s.done=true;continue;}
            if(s.aim==null){if(!s.sawAimWait){aimWait++;s.sawAimWait=true;}s.waitKind="弹道";state="等待本枪原生TargetPos，完整射击批次最多短等25ms";continue;}
            if(s.self==null)s.self=owner.selfSnapshot();
            s.target=owner.target(now,s.aim,s.self);
            if(s.target==null||s.self==null) {
                // 目标状态或坐标可能在相邻网络事件才到达。保留本枪到原200ms截止，
                // 不放宽身份、阵营、生死、距离或1200ms坐标新鲜度条件。
                if(!s.sawTargetWait){noTarget++;s.sawTargetWait=true;}
                s.waitKind="目标";state="本枪暂未选出有效目标，窗口内重查："+owner.targetDetails();continue;
            }
            boolean headAim=owner.headAim;
            Calibration c=(headAim?headCalibrations:calibrations).get(s.unique);
            long proposed=Math.max(nextIndex+1,c==null?1:c.attack.index+1);
            if(proposed>0xffffffffL)throw new IllegalArgumentException("damage index overflow");
            byte[] body;boolean cold=false;
            if(c!=null&&c.victim==s.target.id&&now>=c.now&&now-c.now<=2000) {
                if(distance(s.self,s.target)>c.maxDistance) {s.waitKind="模板条件";state="标定距离不兼容；空枪透传";continue;}
                // Shoot/Use为两个独立计数器，只接受本枪顺序关联的Use，不外推固定差。
                if(s.use==null||s.use.index<1||s.use.transformed||s.use.special!=0) {
                    s.waitKind="Use";if(!s.sawUseWait){noUse++;s.sawUseWait=true;}
                    state="模板等待本枪Use，不按旧Shoot-Use差猜序号";continue;
                }
                float[] from=position(s.self),to=position(s.target),fire=position(s.self),hit=position(s.target);
                for(int i=0;i<3;i++)fire[i]+=c.muzzleDelta[i];hit[1]+=c.hitHeight;
                long reportServer=owner.cold.serverTime(now,s.use.clientTime);
                if(reportServer<0){s.waitKind="Tick";state="模板等待有效报告时钟";continue;}
                body=c.attack.patch(s.target.id,fire,hit,from,to,s.index,s.use.index-1,reportServer,s.use.clientTime,proposed);
            } else {
                if(c!=null)templateExpired++;
                if(s.use==null&&!s.sawUseWait){noUse++;s.sawUseWait=true;}
                String reason=owner.cold.ready(s.unique,now,s.use);
                if(reason!=null) {
                    if(!s.sawColdWait){coldBlocked++;s.sawColdWait=true;}
                    if("SDK".equals(owner.cold.blockKind)&&!s.sawSdkWait){sdkBlockedShots++;s.sawSdkWait=true;}
                    s.waitKind=owner.cold.blockKind;owner.cold.detail=reason;state="无首次命中路径暂未就绪："+reason;continue;
                }
                if(distance(s.self,s.target)>100) {s.waitKind="距离";state="冷启动目标超过100米，空枪透传";continue;}
                ColdStartState.Use use=s.use;
                // ShootIndex/UseIndex是独立计数器；仅按同枪相邻消息关联，不要求数值相等。
                // 自增前Use与后续报告差1仅覆盖当前已确认的普通单弹丸使用链。
                ColdStartState.Weapon weapon=owner.cold.currentWeapon(s.unique);
                GunCatalog.Gun gun=GunCatalog.get(weapon.item,weapon.level);
                owner.cold.detail="无首次命中输入已就绪；配件={"+weapon.partText+"}；使用基础配置/"+(headAim?"Critical爆头倍率，HeadCore=0/子部位6，高度1.35米":"身体倍率，身体高度1米")+"；时钟/几何仍是实验估计";
                float[] from=position(s.self),to=position(s.target);
                body=DamageCodec.cold(s.id,s.target.id,weapon.item,s.unique,weapon.epic,gun.value(distance(s.self,s.target),headAim),
                    s.index,use.index-1,owner.cold.serverTime(now,use.clientTime),use.clientTime,proposed,owner.cold.sdk(now),from,to,headAim).raw;
                cold=true;
            }
            Message extra=new Message(7,s.prefix);extra.business(DamageCodec.SINGLE,DamageCodec.single(s.id,body));
            Batch last=batches.get(batches.size()-1);last.messages.add(extra);byte[] candidate=encode(batches);
            if(candidate.length>maximum) {last.messages.remove(last.messages.size()-1);if(!s.sawMtuWait){mtuWaits++;s.sawMtuWait=true;}s.waitKind="MTU";state="空枪候选超过MTU预算，本枪保持原样";continue;}
            if(s.sawTargetWait)targetRecovered++;
            long emittedDelay=now-s.now;emittedDelayTotal+=emittedDelay;emittedDelayMax=Math.max(emittedDelayMax,emittedDelay);
            owner.serverDamage.sent(DamageCodec.read(DamageCodec.single(s.id,body),DamageCodec.SINGLE).attacks.get(0),now,true);
            batchCandidate=true;nextIndex=proposed;s.injected=true;s.done=true;missingCandidates++;if(cold)coldCandidates++;owner.lastChange="空枪候选 shoot="+s.index+" use="+(s.use==null?-1:s.use.index-1)+" → "+s.target.id+" damageIndex="+proposed+" 模式="+(cold?"cold":"template")+" 部位="+(headAim?"HeadCore(0)":"原模式");
            state=(cold?"无首次命中冷启动候选":"标定候选")+"已构造="+missingCandidates+"（几何/倍率/时钟仍有限制，实际扣血待验收）";baseline=candidate;
            break;
        }
        Iterator<Shot> old=shots.values().iterator();while(old.hasNext())if(now-old.next().now>10000)old.remove();
        if(shots.size()>1024||nativeIndices.size()>16384)throw new IllegalArgumentException("session history limit");
        return Arrays.equals(queue,baseline)?queue:baseline;
    }
    void cancelPendingShots(){for(Shot s:shots.values())if(!s.injected)s.done=true;}
    private void learn(DamageCodec.Attack a,long now) {
        // 同一原生报告的 FirePos 与 FromPos 属于同一枪。不能与接收时的另一次
        // Transform 坐标混算，否则移动/延迟或坐标暂时过期会误拒绝真实命中。
        // 已有33条真实样本 FirePos-FromPos 的Y约1.27～1.29米，X/Z均接近0。
        float h=a.hit[1]-a.to[1];
        if(h<0.4f||h>2.1f) {reject(a,"原报告命中高度不在当前支持范围："+h);return;}
        Calibration c=new Calibration();c.attack=a;c.now=now;c.victim=a.victim;c.hitHeight=h;
        // 实测合法报告存在Shoot-Use=-9；独立计数器没有非负或<=64的不变量。
        // 后续模板序号必须从本枪真实Use取得，而不是保存这个差值作外推。
        c.muzzleDelta=new float[]{a.fire[0]-a.from[0],a.fire[1]-a.from[1],a.fire[2]-a.from[2]};
        if(Math.abs(c.muzzleDelta[0])>2||Math.abs(c.muzzleDelta[1])>3||Math.abs(c.muzzleDelta[2])>2) {reject(a,"原报告枪口偏移超出支持范围");return;}
        calibrations.put(a.unique,c);if(a.part==DamageCodec.HEAD_CORE_PART)headCalibrations.put(a.unique,c);learned++;lastLearn="unique="+a.unique+" shoot="+a.shoot+" use="+a.use+" signedDelta="+(a.shoot-a.use)+" part="+a.part;
        state="已获得当前武器标定；部位/伤害/SDK快照均保留原报告";
    }
    private long index(long original) {
        if(original<=0)throw new IllegalArgumentException("missing damage index");
        Long existing=nativeIndices.get(original);if(existing!=null)return existing;
        long mapped=Math.max(original,nextIndex+1);if(mapped>0xffffffffL)throw new IllegalArgumentException("index overflow");
        nativeIndices.put(original,mapped);nextIndex=mapped;return mapped;
    }
    private static float[] position(UtpCodec.Player p) {return new float[]{p.x,p.y,p.z};}
    private static double distance(UtpCodec.Player a,UtpCodec.Player b) {if(a==null||b==null)return Double.POSITIVE_INFINITY;double x=a.x-b.x,y=a.y-b.y,z=a.z-b.z;return Math.sqrt(x*x+y*y+z*z);}
    private static String key(long unique,long shot) {return unique+":"+shot;}
    private static long[] shot(byte[] b) {
        C r=new C(b);int f=r.n(1);if((f&128)!=0)throw new IllegalArgumentException("shot flags");int[] widths={0,1,2,4};long unique=r.u(widths[f&3]),index=r.u(widths[(f>>2)&3]);
        if((f&16)!=0&&r.n(1)!=0)throw new IllegalArgumentException("transformed weapon");
        int count=(f&32)!=0?r.n(1):1;if((f&64)!=0)r.n(1);if(r.p!=b.length)throw new IllegalArgumentException("shot trailing");return new long[]{unique,index,count};
    }
    private static List<Batch> parse(byte[] queue) {
        C q=new C(queue);List<Batch> out=new ArrayList<>();
        while(q.p<queue.length) {
            int length=q.n(4);C b=new C(q.take(length));int count=b.n(2);if(count>2048)throw new IllegalArgumentException("message count");Batch batch=new Batch();
            for(int i=0;i<count;i++) {int zig=b.packed(1),type=((zig>>>1)^-(zig&1))&255;batch.messages.add(new Message(type,b.take(b.packed(2))));}
            if(b.p!=b.b.length)throw new IllegalArgumentException("batch trailing");out.add(batch);
        }
        if(out.isEmpty())throw new IllegalArgumentException("empty queue");return out;
    }
    private static byte[] encode(List<Batch> batches) {
        ByteArrayOutputStream queue=new ByteArrayOutputStream();
        for(Batch batch:batches) {
            ByteArrayOutputStream b=new ByteArrayOutputStream();write(b,batch.messages.size(),2);
            for(Message m:batch.messages) {int signed=(byte)m.type;packed(b,(signed<<1)^(signed>>31),1);packed(b,m.body.length,2);b.write(m.body,0,m.body.length);}
            byte[] value=b.toByteArray();write(queue,value.length,4);queue.write(value,0,value.length);
        }
        return queue.toByteArray();
    }
    private static void packed(ByteArrayOutputStream b,int value,int bits) {int n=1;while(n<4&&((long)value<<bits)>=(1L<<(n*8)))n++;long v=((long)value<<bits)|(n-1);write(b,v,n);}
    private static void write(ByteArrayOutputStream out,long n,int size) {for(int i=0;i<size;i++)out.write((int)(n>>>(8*i)));}
    private static final class C {
        final byte[] b;int p;C(byte[] b){this.b=b;}
        byte[] take(int n){if(n<0||p>b.length-n)throw new IllegalArgumentException("short hit packet");byte[] v=Arrays.copyOfRange(b,p,p+n);p+=n;return v;}
        long u(int n){byte[] v=take(n);long k=0;for(int i=0;i<n;i++)k|=(long)(v[i]&255)<<(8*i);return k;}
        int n(int n){return (int)u(n);}
        int packed(int bits){int first=n(1),n=(first&((1<<bits)-1))+1;long v=first;for(int i=1;i<n;i++)v|=(long)this.n(1)<<(8*i);v>>>=bits;if(v>Integer.MAX_VALUE)throw new IllegalArgumentException("packed");return (int)v;}
    }
}