package local.minifire.root;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** 固定构建 UTP 旁路状态与可靠命中候选入口；未知格式不猜字段，动态效果待验收。 */
public final class UtpCodec {
    public static final int TRANSFORM = 0x21d5f75b;
    public static final int TRAJECTORY = 0x55fecae6;
    public static final class Player {
        public final int id;
        public final float x, y, z, rotation;
        public final long seen;
        Player(int id, float x, float y, float z, float rotation, long seen) {
            this.id=id; this.x=x; this.y=y; this.z=z; this.rotation=rotation; this.seen=seen;
        }
    }
    private final ConcurrentHashMap<Integer,Player> players = new ConcurrentHashMap<>();
    private final PlayerRoster roster=new PlayerRoster();
    private final ReliableObserver reliable=new ReliableObserver();
    private final HitEngine hits=new HitEngine(this);
    private final ReliableEditor outgoingReliable=new ReliableEditor();
    private final SkinEditor skins=new SkinEditor(roster);
    private final InboundRequestStream incomingReliable=new InboundRequestStream(skins);
    private final InboundSkinReorder incomingSkins=new InboundSkinReorder(incomingReliable);
    final ColdStartState cold=new ColdStartState();
    final ServerDamageTrace serverDamage=new ServerDamageTrace();
    private long lastNow;
    static final long SHOT_AIM_MS=200;
    static final class Aim {
        final long serial,seen;final int player;final float x,y,z;
        Aim(long serial,long seen,int player,float[] p){this.serial=serial;this.seen=seen;this.player=player;x=p[0];y=p[1];z=p[2];}
    }
    private long aimSerial;private Aim latestAim;private final List<Aim> aims=new ArrayList<>();
    synchronized long aimFloor(){return aimSerial;}
    synchronized Aim claimAim(long shotAt,long now,int player,long floor,long ceiling) {
        // 弹道实包在Shoot之后发出，只按同玩家、时间窗口、一次性顺序关联，不复用上一枪方向。
        for(int i=0;i<aims.size();i++) {
            Aim a=aims.get(i);
            if(a.serial>floor&&a.serial<=ceiling&&a.player==player&&a.seen>=shotAt&&a.seen-shotAt<=SHOT_AIM_MS&&now>=a.seen&&now-a.seen<=SHOT_AIM_MS) {
                aims.remove(i);return a;
            }
        }
        return null;
    }
    public volatile float targetAngle;

    private Player selfPosition;
    private byte[] inboundToken,outboundToken;
    public volatile String selectionState="等待本端身份与队伍表";
    public volatile float targetDistance;
    public final AtomicLong coordinates = new AtomicLong();
    public final AtomicLong trajectories = new AtomicLong();
    public final AtomicLong rewritten = new AtomicLong();
    public final AtomicLong malformed = new AtomicLong();
    public volatile int selfId;
    public volatile int targetId;
    public volatile boolean rewriteEnabled;
    public volatile boolean headAim=true;
    synchronized void setHeadAim(boolean enabled) {
        if(headAim==enabled)return;
        // 切换只取消未提交候选/弹道，不清空已有Index与可靠重传映射。
        cancelPendingShots();headAim=enabled;
    }
    synchronized void setSkin(boolean enabled,boolean all,int preset,String parts){skins.configure(enabled,all,preset,parts);incomingSkins.configure(enabled);}
    public synchronized String skinState(){return skins.status()+" / "+incomingSkins.status();}
    public volatile float targetHeight;
    public volatile String lastChange="尚未改写";
    private static final long FRESH_MS=1200;

    public synchronized List<Player> snapshot() {
        List<Player> out=new ArrayList<>(players.values());
        Collections.sort(out, Comparator.comparingInt(p -> p.id));
        return out;
    }
    public synchronized String relation(int id) {return roster.relation(selfId,id);}
    public synchronized List<PlayerRoster.Identity> identities() {return roster.snapshot();}
    public synchronized String reliableState() {return reliable.state+" / "+outgoingReliable.state+" / 入站逐段："+incomingReliable.state;}
    public synchronized String hitState() {
        // 传输故障优先，避免把根本没进解析器的命中误报成玩家“没有命中”。
        String transport=outgoingReliable.blocked()?outgoingReliable.state:incomingReliable.blocked()?incomingReliable.state:reliable.blocked()?reliable.state:null;
        return cold.status(lastNow)+" / "+(transport==null?"":"可靠流未同步："+transport+" / ")+hits.diagnostics()+" 原生="+hits.nativeReports+" 空枪候选="+hits.missingCandidates+" 重定向="+hits.redirected+" 晚到原生命中保留="+hits.lateSuppressed+" 不支持="+hits.unsupported+" / "+roster.lifeDiagnostics()+" / "+serverDamage.diagnostics(lastNow);
    }
    synchronized String targetDetails() {return selectionState+" 本端="+selfId+" 目标="+targetId+" 距离="+targetDistance+" 夹角="+targetAngle;}
    synchronized Player selfSnapshot() {return selfPosition;}
    synchronized List<ReliableEditor.Result> reliablePacket(int id,byte[] udp,boolean out,long now,int maxUdp) {
        if(out)return outgoingReliable.feed(id,udp,now,maxUdp,hits);
        // 入站常规段即时交付；仅已定位的跨包外观字段做有限等待，不等待整批初始化。
        return incomingSkins.feed(id,udp,now,cold,rewriteEnabled);
    }
    /** 弹道/坐标等只读观察完成后，立即尝试释放同一连接的射击批次。 */
    synchronized List<ReliableEditor.Result> resumeReliable(long now) {return outgoingReliable.resume(now);}
    synchronized List<ReliableEditor.Result> expireReliable(long now) {List<ReliableEditor.Result> releases=outgoingReliable.expire(now);releases.addAll(incomingSkins.expire(now));return releases;}
    synchronized boolean pendingReliable() {return outgoingReliable.hasPending()||incomingSkins.hasPending();}
    synchronized void cancelPendingShots(){hits.cancelPendingShots();aims.clear();latestAim=null;}
    public synchronized String lifeState(int id) {return roster.lifeDetail(id);}
    /** 界面只展示最近真实弹道的角度选择，不消费弹道或影响射击关联。 */
    public synchronized Player target(long now) {
        Aim aim=latestAim;
        return target(now,aim,selfPosition);
    }
    synchronized Player target(long now,Aim aim,Player origin) {
        targetId=0;targetDistance=targetAngle=0;
        Player self=selfPosition;PlayerRoster.Identity me=roster.get(selfId);
        if(!reliable.healthy()){selectionState="可靠队伍消息尚未完整，暂停选敌";return null;}
        if(me==null){selectionState="等待本端TeamId映射";return null;}
        if(!Boolean.TRUE.equals(me.alive)||Boolean.TRUE.equals(me.offline)){selectionState="本端死亡、零血量或存活未知";return null;}
        if(self==null||!fresh(self,now)||origin==null||!fresh(origin,now)){selectionState="本端坐标过期";return null;}
        if(aim==null||aim.player!=selfId||now<aim.seen||now-aim.seen>SHOT_AIM_MS){selectionState="等待本枪新鲜弹道方向，不回退距离最近";return null;}
        // 不假称读取了相机：起点沿用已确认普通枪视线高度近似，终点为本枪原生TargetPos。
        double ox=origin.x,oy=origin.y+1.28,oz=origin.z;
        double ax=aim.x-ox,ay=aim.y-oy,az=aim.z-oz;
        double length=Math.sqrt(ax*ax+ay*ay+az*az);
        if(!Double.isFinite(length)||length<0.05){selectionState="本枪弹道方向退化";return null;}
        ax/=length;ay/=length;az/=length;
        Player best=null;double bestCos=-1,bestDistance=Double.POSITIVE_INFINITY;
        for(Player candidate:players.values()) {
            if(candidate.id==selfId||!fresh(candidate,now))continue;
            PlayerRoster.Identity identity=roster.get(candidate.id);
            if(identity==null||me.team.equals(identity.team)||!identity.damageable())continue;
            // 索敌角度与候选命中高度使用同一模式；没有骨骼坐标，不宣称精确头骨跟踪。
            double px=candidate.x-ox,py=candidate.y+(headAim?DamageCodec.HEAD_CORE_HEIGHT:DamageCodec.BODY_HEIGHT)-oy,pz=candidate.z-oz;
            double rayLength=Math.sqrt(px*px+py*py+pz*pz);
            double dx=candidate.x-origin.x,dy=candidate.y-origin.y,dz=candidate.z-origin.z;
            double squared=dx*dx+dy*dy+dz*dz;
            if(rayLength<0.05||squared>10000)continue;
            double cosine=(ax*px+ay*py+az*pz)/rayLength;
            if(!Double.isFinite(cosine)||cosine<=0)continue; // 背后不选；不虚构FOV或可见性。
            if(cosine>bestCos||cosine==bestCos&&(squared<bestDistance||squared==bestDistance&&(best==null||candidate.id<best.id))) {
                best=candidate;bestCos=cosine;bestDistance=squared;
            }
        }
        if(best==null){selectionState="准星前方100米内无身份/存活/无敌状态交叉通过目标";return null;}
        targetId=best.id;targetDistance=(float)Math.sqrt(bestDistance);
        targetAngle=(float)Math.toDegrees(Math.acos(Math.max(-1,Math.min(1,bestCos))));
        selectionState="准星方向最近ID="+best.id+" 夹角="+targetAngle+" 距离="+targetDistance+" 生死={"+roster.lifeDetail(best.id)+"}";
        return best;
    }
    private static boolean fresh(Player p,long now) {return now>=p.seen && now-p.seen<=FRESH_MS;}
    private void resetSession() {
        if(pendingReliable())throw new IllegalStateException("会话变化时仍有可靠包待释放，请停止并重进对局");
        if(incomingSkins.hasPending())throw new IllegalStateException("连接更换时仍有入站乱序包，停止并由后端清理待判决ID");
        players.clear();aims.clear();latestAim=null;aimSerial=0;roster.clear();reliable.reset();hits.reset();cold.reset();serverDamage.reset();outgoingReliable.reset();incomingReliable.reset();incomingSkins.reset();skins.reset();selfPosition=null;selfId=0;targetId=0;targetDistance=0;
        inboundToken=null;outboundToken=null;selectionState="新会话，等待队伍与复活消息";
    }

    /** out=true 表示游戏出站；now 必须用单调时钟，目标超过1.2秒即不再改写。 */
    public synchronized byte[] process(byte[] udp, boolean out, long now) {
        lastNow=now;
        // 实抓曾出现两个完整UTP块聚合在一个系统记录中。只在同token头且两侧
        // 长度队列与batch消息边界全部闭合时拆给观察器，绝不盲搜后直接截流。
        if(udp.length>23 && (udp[0]&255)==4 && (udp[1]&255)==2) {
            for(int at=10;at<=udp.length-13;at++) {
                boolean same=true;
                for(int i=0;i<10;i++) if(udp[at+i]!=udp[i]) {same=false;break;}
                if(!same || !completeChunk(udp,0,at) || !completeChunk(udp,at,udp.length)) continue;
                byte[] left=Arrays.copyOfRange(udp,0,at),right=Arrays.copyOfRange(udp,at,udp.length);
                byte[] a=processSingle(left,out,now),b=processSingle(right,out,now);
                if(a==left && b==right) return udp;
                ByteArrayOutputStream joined=new ByteArrayOutputStream();
                joined.write(a,0,a.length);joined.write(b,0,b.length);return joined.toByteArray();
            }
        }
        return processSingle(udp,out,now);
    }
    /** 无副作用的边界验证；不接收可靠流片段作为合并包的切割依据。 */
    static boolean completeChunk(byte[] b,int start,int end) {
        try {
            if(end-start<13 || (b[start]&255)!=4 || (b[start+1]&255)!=2) return false;
            int pipeline=b[start+10]&255,pos;
            if(pipeline==3) {
                if(end-start<23 || u16(b,start+11)!=0) return false;
                pos=start+23;
            } else if(pipeline==1 || pipeline==2) {
                int fragment=start+(pipeline==1?11:13);
                if(fragment+2>end || (u16(b,fragment)&0xc000)!=0xc000) return false;
                pos=fragment+2;
            } else return false;
            Cursor queue=new Cursor(b,pos,end);int batches=0;
            while(queue.remaining()>0) {
                int size=queue.i32();queue.require(size);
                if(size<2) return false;
                Cursor batch=new Cursor(b,queue.pos,queue.pos+size);int count=batch.u16();
                if(count>2048) return false;
                for(int i=0;i<count;i++) {batch.packed(1);int n=batch.packed(2);batch.require(n);batch.pos+=n;}
                if(batch.remaining()!=0) return false;
                queue.pos+=size;batches++;
            }
            return batches>0;
        } catch(IllegalArgumentException e) {return false;}
    }
    private byte[] processSingle(byte[] udp, boolean out, long now) {
        if(udp.length<10) return udp;
        int packetType=udp[0]&255;
        if(packetType==3 && (udp[1]&255)==0) {resetSession();return udp;}
        if(packetType!=4 || (udp[1]&255)!=2 || udp.length<13) return udp;
        byte[] token=Arrays.copyOfRange(udp,2,10);
        byte[] previous=out?outboundToken:inboundToken;
        if(previous!=null && !Arrays.equals(previous,token)) resetSession();
        if(out) outboundToken=token;else inboundToken=token;
        int pipeline=udp[10]&255;
        if(pipeline==3) {
            // 可靠包只旁路观察，用于队伍/生死消息，原报文字节完全不改。
            if(!out && udp.length>=23 && u16(udp,11)==0) {
                reliable.feed(u16(udp,15),Arrays.copyOfRange(udp,23,udp.length),now,(batch,time)->{
                    try {processBatch(batch,false,time);} catch(IllegalArgumentException e) {roster.clear();malformed.incrementAndGet();}
                });
            }
            return udp;
        }
        if (pipeline!=1 && pipeline!=2) return udp;
        int fragmentAt=pipeline==1?11:13;
        if (udp.length<fragmentAt+2) return udp;
        if ((u16(udp,fragmentAt)&0xc000)!=0xc000) return udp;
        int headerEnd=fragmentAt+2;
        try {
            Cursor queue=new Cursor(udp,headerEnd,udp.length);
            ByteArrayOutputStream packets=new ByteArrayOutputStream();
            packets.write(udp,0,headerEnd);
            boolean changed=false;
            while (queue.pos<queue.end) {
                int size=queue.i32();
                if (size<2 || size>queue.remaining()) throw new IllegalArgumentException("queue length");
                byte[] batch=queue.take(size);
                byte[] replacement=processBatch(batch,out,now);
                changed|=replacement!=batch;
                writeInt(packets,replacement.length,4);
                packets.write(replacement,0,replacement.length);
            }
            return changed?packets.toByteArray():udp;
        } catch (IllegalArgumentException e) {
            // 解析不完整时绝不转发半改写报文，原封不动回退。
            malformed.incrementAndGet();
            return udp;
        }
    }

    private byte[] processBatch(byte[] batch,boolean out,long now) {
        Cursor r=new Cursor(batch,0,batch.length);
        int count=r.u16();
        if (count>2048) throw new IllegalArgumentException("batch count");
        ByteArrayOutputStream result=new ByteArrayOutputStream();
        writeInt(result,count,2);
        boolean changed=false;
        for (int i=0;i<count;i++) {
            int typeStart=r.pos;
            int zigzag=r.packed(1);
            int type=((zigzag>>>1)^-(zigzag&1))&255;
            byte[] typeBytes=Arrays.copyOfRange(batch,typeStart,r.pos);
            int size=r.packed(2);
            byte[] body=r.take(size);
            if(!out) {roster.observeMessage(type,body);if(type==13)cold.tick(body,now);}
            byte[] replacement=type==7?processNamed(body,out,now):body;
            changed|=replacement!=body;
            result.write(typeBytes,0,typeBytes.length);
            packedSize(result,replacement.length);
            result.write(replacement,0,replacement.length);
        }
        if (r.remaining()!=0) throw new IllegalArgumentException("batch trailing");
        return changed?result.toByteArray():batch;
    }

    private byte[] processNamed(byte[] body,boolean out,long now) {
        if (body.length<7) return body;
        int named=body[0]&255;
        if (out && named!=1 && named!=2 || !out && named!=4) return body;
        int at=out && named==1?2:1;
        if (body.length<at+6) return body;
        int id=u16(body,at),hash=i32(body,at+2),offset=at+6;
        if(!out && (hash==PlayerRoster.DEAD || hash==PlayerRoster.REBORN)) roster.observeLife(hash,Arrays.copyOfRange(body,offset,body.length));
        if(!out&&hash==ServerDamageTrace.BROADCAST) {
            byte[] report=Arrays.copyOfRange(body,offset,body.length);
            roster.observeDamageResult(report);serverDamage.observe(report,selfId,now);
        }
        if (hash==TRANSFORM) {
            Cursor r=new Cursor(body,offset,body.length);
            float[] v=readVector(r);
            float rotation=r.i16()/10.0f;
            if (r.remaining()!=0) throw new IllegalArgumentException("transform trailing");
            if (out) {selfId=id;selfPosition=new Player(id,v[0],v[1],v[2],rotation,now);}
            else players.put(id,new Player(id,v[0],v[1],v[2],rotation,now));
            coordinates.incrementAndGet();
        } else if (hash==TRAJECTORY) {
            Cursor r=new Cursor(body,offset,body.length);
            int muzzle=r.u8();
            float[] aim=readVector(r);
            if (r.remaining()!=0) throw new IllegalArgumentException("trajectory trailing");
            if(out&&id==selfId&&muzzle==0) {
                latestAim=new Aim(++aimSerial,now,id,aim);aims.add(latestAim);
                while(!aims.isEmpty()&&(aims.size()>32||now-aims.get(0).seen>SHOT_AIM_MS))aims.remove(0);
            }
            trajectories.incrementAndGet();
            // v0.1 的纯特效改写已实测无效；本候选不再改 TargetPos。
            return body;
            // 命中候选由可靠管线 HitEngine 单独处理。
        }
        return body;
    }

    private static boolean valid(float x) { return Float.isFinite(x) && Math.abs(x)<=3276.7f; }
    private static float[] readVector(Cursor r) {
        int flags=r.u8();
        if ((flags&0xc0)!=0) throw new IllegalArgumentException("vector flags");
        float[] v=new float[3];
        for (int i=0;i<3;i++) {
            int magnitude=(flags&(1<<(i+3)))!=0?r.u16():0;
            v[i]=((flags&(1<<i))!=0?1:-1)*magnitude/20.0f;
        }
        return v;
    }
    private static void writeVector(ByteArrayOutputStream out,float x,float y,float z) {
        float[] v={x,y,z};int[] magnitude=new int[3];int flags=0;
        for (int i=0;i<3;i++) {
            magnitude[i]=(int)(Math.abs(v[i])*20.0f);
            if (v[i]>=0) flags|=1<<i;
            if (magnitude[i]!=0) flags|=1<<(i+3);
        }
        out.write(flags);
        for (int i=0;i<3;i++) if (magnitude[i]!=0) writeInt(out,magnitude[i],2);
    }
    private static void packedSize(ByteArrayOutputStream out,int value) {
        int bytes=1;
        while (bytes<4 && ((long)value<<2)>=(1L<<(bytes*8))) bytes++;
        long raw=((long)value<<2)|(bytes-1);
        for (int i=0;i<bytes;i++) out.write((int)(raw>>>(8*i))&255);
    }
    static int u16(byte[] b,int at) {return (b[at]&255)|((b[at+1]&255)<<8);}
    static int i32(byte[] b,int at) {return u16(b,at)|(u16(b,at+2)<<16);}
    private static void writeInt(ByteArrayOutputStream b,int value,int size) {
        for (int i=0;i<size;i++) b.write((value>>>(i*8))&255);
    }
    private static final class Cursor {
        final byte[] b;final int end;int pos;
        Cursor(byte[] b,int start,int end) {this.b=b;this.pos=start;this.end=end;}
        int remaining() {return end-pos;}
        void require(int n) {if(n<0 || n>remaining()) throw new IllegalArgumentException("short data");}
        int u8() {require(1);return b[pos++]&255;}
        int u16() {require(2);int x=UtpCodec.u16(b,pos);pos+=2;return x;}
        int i16() {return (short)u16();}
        int i32() {require(4);int x=UtpCodec.i32(b,pos);pos+=4;return x;}
        byte[] take(int n) {require(n);byte[] x=Arrays.copyOfRange(b,pos,pos+n);pos+=n;return x;}
        int packed(int bits) {
            int first=u8(),n=(first&((1<<bits)-1))+1;
            long value=first;
            for(int i=1;i<n;i++) value|=(long)u8()<<(i*8);
            value>>>=bits;
            if(value>Integer.MAX_VALUE) throw new IllegalArgumentException("packed size overflow");
            return (int)value;
        }
    }
}