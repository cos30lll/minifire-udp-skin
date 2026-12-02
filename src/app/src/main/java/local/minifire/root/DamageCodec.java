package local.minifire.root;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 固定构建伤害消息的线格式读取/重写。以原生 Reader 的存在位顺序为准，不用内存偏移。
 * 非空颜色前缀暂未还原，遇到即拒绝；未知位、非有限数值、尾部数据均不生成候选。
 * 保留未修改字段及原始SDK附加数据，不虚构命中法向、护甲结算或服务器结果。
 */
final class DamageCodec {
    static final int SINGLE=0xf7bc9c42, SET=0x39ca3bd4;
    // 固定SO GetGunDamageRateWithPart RVA 0x1f92e64 / 跳表0x682cfe8：
    // HeadCore=0走CriticalDamageRate，名称为Head的1实际走HeartDamageRate。
    static final int HEAD_CORE_PART=0, HEAD_CORE_SUBPART=6;
    // 7条历史自然HeadCore实包高度的中位数约1.3500018米；仅作为冷启动近似。
    // 子部位6只在现有普通玩家样本中确认，不代表全部模型/蹲伏姿态。
    static final float HEAD_CORE_HEIGHT=1.35f, BODY_HEIGHT=1.0f;
    static final class Span {
        final int at,size;
        Span(int at,int size) {this.at=at;this.size=size;}
    }
    static final class Attack {
        byte[] raw,data2;
        final Map<String,Span> spans=new HashMap<>();
        int attacker,victim,item,part,sourceType,damageType,victimType,hitPartIndex,through,wall;
        long shoot,use,serverTime,clientTime,index,unique;
        float value,finalDamage;boolean hasResult,resultDead;int attackRes;
        float[] fire,hit,from,to,direction;
        boolean isUseAttack;
        int uniqueAt,uniqueEnd;
        /**
         * 固定 dump 的 EDamagePart 是 HeadCore=0、Head=1、Body=2、Limb=3。
         * 旧版 part==1 并非“胸部”，会把真正的身体命中静默排除。
         * 接受已知部位，但必须保留原报告的部位、子部位和伤害，不能把头伤当身体伤。
         */
        boolean usable() {return unusableReason()==null;}
        String unusableReason() {
            if(attacker<=0||victim<=0||item<=0||unique<=0)return "缺少玩家/武器实例身份";
            if(!isUseAttack||damageType!=1||victimType!=1)return "不是普通枪械直接玩家伤害";
            if(part<0||part>3)return "未知命中部位="+part;
            if(through!=0||wall!=0)return "穿透或穿墙报告暂不作标定";
            if(value<=0||!Float.isFinite(value))return "伤害数值无效";
            if(fire==null||hit==null||from==null||to==null||direction==null)return "缺少命中几何字段";
            if(!spans.containsKey("Index")||!spans.containsKey("HitPartIndex")||!spans.containsKey("FirePos"))return "缺少必要可写字段";
            if(!Data2Codec.valid(data2))return "SDK快照格式或CRC不支持";
            return null;
        }
        byte[] patch(int victimId,float[] fireAt,float[] hitAt,float[] fromAt,float[] toAt,
                     long newShoot,long newUse,long newServer,long newClient,long newIndex) {
            Map<String,byte[]> updates=new HashMap<>();
            put(updates,"Victim",integer(victimId,4));put(updates,"FirePos",vector(fireAt));
            put(updates,"HitPos",vector(hitAt));put(updates,"FromPos",vector(fromAt));put(updates,"ToPos",vector(toAt));
            float[] v=new float[3];double length=0;
            for(int i=0;i<3;i++) {v[i]=hitAt[i]-fireAt[i];length+=(double)v[i]*v[i];}
            length=Math.sqrt(length);if(length<0.01||!Double.isFinite(length)) throw new IllegalArgumentException("zero direction");
            for(int i=0;i<3;i++)v[i]/=length;
            put(updates,"FireDirection",vector(v));put(updates,"Index",integer(newIndex,4));
            ByteArrayOutputStream u=new ByteArrayOutputStream();u.write(isUseAttack?1:0);
            long[] values={newShoot,newUse,newServer,newClient};int[] widths=new int[4];int flag=0;
            for(int i=0;i<4;i++) {long n=values[i];if(n<0||n>0xffffffffL)throw new IllegalArgumentException("unique overflow");int code=n==0?0:n<=255?1:n<=65535?2:3;flag|=code<<(2*i);widths[i]=new int[]{0,1,2,4}[code];}
            u.write(flag);for(int i=0;i<4;i++)write(u,values[i],widths[i]);
            return rebuild(updates,u.toByteArray());
        }
        byte[] remap(long newIndex) {
            if(newIndex==index)return raw;
            Map<String,byte[]> updates=new HashMap<>();put(updates,"Index",integer(newIndex,4));
            return rebuild(updates,null);
        }
        private void put(Map<String,byte[]> m,String key,byte[] value) {
            Span s=spans.get(key);if(s==null||s.size!=value.length)throw new IllegalArgumentException("missing "+key);m.put(key,value);
        }
        private byte[] rebuild(Map<String,byte[]> changes,byte[] uniqueBody) {
            byte[] patched=raw.clone();
            for(Map.Entry<String,byte[]> e:changes.entrySet())System.arraycopy(e.getValue(),0,patched,spans.get(e.getKey()).at,e.getValue().length);
            if(uniqueBody==null)return patched;
            ByteArrayOutputStream out=new ByteArrayOutputStream();out.write(patched,0,uniqueAt);out.write(uniqueBody,0,uniqueBody.length);out.write(patched,uniqueEnd,patched.length-uniqueEnd);return out.toByteArray();
        }
    }
    static final class Report {
        int source;boolean set;final List<Attack> attacks=new ArrayList<>();
        byte[] encode(List<byte[]> values) {
            ByteArrayOutputStream out=new ByteArrayOutputStream();write(out,source,2);
            if(set)write(out,values.size(),4);else if(values.size()!=1)throw new IllegalArgumentException("single count");
            for(byte[] a:values)out.write(a,0,a.length);return out.toByteArray();
        }
    }
    static Report read(byte[] body,int hash) {
        R r=new R(body);Report out=new Report();out.source=r.n(2);out.set=hash==SET;
        if(hash!=SINGLE&&hash!=SET)throw new IllegalArgumentException("damage type");
        int count=out.set?r.n(4):1;if(count<0||count>128)throw new IllegalArgumentException("damage count");
        for(int i=0;i<count;i++)out.attacks.add(attack(r));
        if(r.p!=body.length)throw new IllegalArgumentException("damage trailing");return out;
    }
    /** 服务端广播没有fromPlayerNetId前缀；严格闭合，未知子块不猜长度。 */
    static Attack readServer(byte[] body) {
        R r=new R(body);Attack a=attack(r,true);
        if(r.p!=body.length||!a.hasResult)throw new IllegalArgumentException("server result boundary/presence");
        return a;
    }
    private static Attack attack(R r) {return attack(r,false);}
    private static Attack attack(R r,boolean server) {
        int start=r.p;Attack a=new Attack();if(r.n(1)!=0)throw new IllegalArgumentException("nonzero equip color");
        int f=r.n(4);if((f&~0x00ff03ff)!=0)throw new IllegalArgumentException("damage flags");
        if((f&1)!=0)r.n(1);
        if((f&2)!=0)a.damageType=r.n(1);
        if((f&4)!=0)a.value=r.f(a,start,"DamageVal");
        if((f&8)!=0)a.victim=r.n(a,start,"Victim",4);
        if((f&16)!=0)a.attacker=r.n(a,start,"Attacker",4);
        if((f&32)!=0)a.item=r.n(a,start,"Item",4);
        if((f&64)!=0)a.sourceType=r.n(1);
        if((f&128)!=0)a.part=r.n(a,start,"HitPart",1);
        if((f&256)!=0)a.victimType=r.n(1);
        if((f&512)!=0)a.fire=r.v(a,start,"FirePos");
        if((f&0x10000)!=0) {
            int w=r.n(1);if((w&128)!=0)throw new IllegalArgumentException("weapon flags");
            if((w&1)!=0)r.n(1);if((w&2)!=0)r.n(1);if((w&4)!=0)r.n(4);if((w&8)!=0)r.n(4);if((w&16)!=0)r.n(2);
            if((w&32)!=0)a.hit=r.v(a,start,"HitPos");if((w&64)!=0)r.n(4);
        }
        if((f&0x20000)!=0) {int g=r.n(1);if((g&~7)!=0)throw new IllegalArgumentException("gun flags");if((g&1)!=0)a.through=r.n(2);if((g&2)!=0)a.wall=r.n(2);if((g&4)!=0)r.n(1);}
        if((f&0x40000)!=0) {
            a.uniqueAt=r.p-start;a.isUseAttack=r.bool();int u=r.n(1);int[] sizes={0,1,2,4};
            a.shoot=r.u(sizes[u&3]);a.use=r.u(sizes[(u>>2)&3]);a.serverTime=r.u(sizes[(u>>4)&3]);a.clientTime=r.u(sizes[(u>>6)&3]);a.uniqueEnd=r.p-start;
        }
        if((f&0x100000)!=0) {
            int v=r.n(1);if((v&1)!=0)a.index=r.n(a,start,"Index",4)&0xffffffffL;
            if((v&2)!=0)a.from=r.v(a,start,"FromPos");if((v&4)!=0)a.to=r.v(a,start,"ToPos");
            if((v&8)!=0)r.n(2);if((v&16)!=0)r.n(4);if((v&32)!=0)a.unique=r.u(4);if((v&64)!=0)r.bool();
            if((v&128)!=0) {int len=r.n(4);if(len<0||len>4096)throw new IllegalArgumentException("data2 length");a.data2=r.take(len);}
        }
        if((f&0x200000)!=0) {int g=r.n(1);if((g&~1)!=0)throw new IllegalArgumentException("direction flags");if((g&1)!=0)a.direction=r.v(a,start,"FireDirection");}
        if((f&0x400000)!=0) {int o=r.n(1);if((o&~7)!=0)throw new IllegalArgumentException("other flags");if((o&1)!=0)r.n(4);if((o&2)!=0)a.hitPartIndex=r.n(a,start,"HitPartIndex",1);if((o&4)!=0) {int n=r.n(4);if(n<0||n>4096)throw new IllegalArgumentException("buffers");r.take(n*2);}}
        if(server&&(f&0x80000)!=0)throw new IllegalArgumentException("server client-info block unconfirmed");
        if((f&0x800000)!=0) {
            if(!server)throw new IllegalArgumentException("server result on client report");
            // AttackResInfo Reader RVA 0x2b6c72c：只序列化6个存在位；
            // ReallyDamageVal/DeathReason虽有内存声明，当前Reader没有写入线格式。
            int result=r.n(1);if((result&~63)!=0)throw new IllegalArgumentException("result flags");
            a.hasResult=true;
            if((result&1)!=0)a.resultDead=r.bool();
            if((result&2)!=0)a.attackRes=r.n(1);
            if((result&4)!=0){a.finalDamage=Float.intBitsToFloat(r.n(4));if(!Float.isFinite(a.finalDamage))throw new IllegalArgumentException("result damage");}
            if((result&8)!=0)r.bool();if((result&16)!=0)r.n(1);if((result&32)!=0)r.n(1);
        }
        a.raw=Arrays.copyOfRange(r.b,start,r.p);return a;
    }
    /**
     * 不依赖首次命中报告的身体/HeadCore候选编码器。视线高度沿用1.28米。
     * 原模式身体高度1米/子部位1；追头模式高度1.35米/子部位6。
     * 两种冷启动几何及固定方向1均是实验近似，非实时碰撞体或姿态重建。
     * 配置伤害只覆盖基础倍率，编码成功不等同于服务端伤害通过。
     */
    static Attack cold(int source,int victim,int item,long unique,int epic,float damage,
                       long shoot,long use,long server,long client,long index,byte[] sdk,
                       float[] from,float[] to,boolean headAim) {
        if(!Data2Codec.valid(sdk))throw new IllegalArgumentException("cold Data2");
        float[] fire=from.clone(),hit=to.clone();fire[1]+=1.28f;hit[1]+=headAim?HEAD_CORE_HEIGHT:BODY_HEIGHT;
        float[] direction=new float[3];double length=0;
        for(int i=0;i<3;i++){direction[i]=hit[i]-fire[i];length+=(double)direction[i]*direction[i];}
        length=Math.sqrt(length);if(length<0.01)throw new IllegalArgumentException("cold zero direction");
        for(int i=0;i<3;i++)direction[i]/=length;
        ByteArrayOutputStream out=new ByteArrayOutputStream();out.write(0);write(out,0x7703be,4);
        out.write(1);write(out,Float.floatToRawIntBits(damage),4);write(out,victim,4);write(out,source,4);write(out,item,4);
        out.write(headAim?HEAD_CORE_PART:2);out.write(1);bytes(out,vector(fire));
        out.write(0x32);out.write(1);write(out,epic,2);bytes(out,vector(hit));
        out.write(4);out.write(1);out.write(1);
        long[] values={shoot,use,server,client};int[] widths=new int[4];int flag=0;
        for(int i=0;i<4;i++){long n=values[i];if(n<0||n>0xffffffffL)throw new IllegalArgumentException("cold unique overflow");int code=n==0?0:n<=255?1:n<=65535?2:3;flag|=code<<(2*i);widths[i]=new int[]{0,1,2,4}[code];}
        out.write(flag);for(int i=0;i<4;i++)write(out,values[i],widths[i]);
        out.write(0xb7);write(out,index,4);bytes(out,vector(from));bytes(out,vector(to));write(out,item,4);write(out,unique,4);write(out,sdk.length,4);bytes(out,sdk);
        out.write(1);bytes(out,vector(direction));out.write(2);out.write(headAim?HEAD_CORE_SUBPART:1);
        return read(single(source,out.toByteArray()),SINGLE).attacks.get(0);
    }
    private static void bytes(ByteArrayOutputStream out,byte[] value){out.write(value,0,value.length);}
    static byte[] single(int source,byte[] attack) {ByteArrayOutputStream out=new ByteArrayOutputStream();write(out,source,2);out.write(attack,0,attack.length);return out.toByteArray();}
    static byte[] integer(long value,int size) {ByteArrayOutputStream b=new ByteArrayOutputStream();write(b,value,size);return b.toByteArray();}
    private static byte[] vector(float[] v) {ByteArrayOutputStream b=new ByteArrayOutputStream();for(float n:v) {if(!Float.isFinite(n))throw new IllegalArgumentException("nonfinite");write(b,Float.floatToRawIntBits(n),4);}return b.toByteArray();}
    private static void write(ByteArrayOutputStream out,long n,int size) {for(int i=0;i<size;i++)out.write((int)(n>>>(8*i)));}
    private static final class R {
        final byte[] b;int p;
        R(byte[] b) {this.b=b;}
        byte[] take(int n) {if(n<0||p>b.length-n)throw new IllegalArgumentException("short damage");byte[] a=Arrays.copyOfRange(b,p,p+n);p+=n;return a;}
        long u(int n) {byte[] a=take(n);long v=0;for(int i=0;i<n;i++)v|=(long)(a[i]&255)<<(8*i);return v;}
        int n(int n) {return (int)u(n);}
        int n(Attack a,int start,String name,int n) {a.spans.put(name,new Span(p-start,n));return n(n);}
        float f(Attack a,int start,String name) {float v=Float.intBitsToFloat(n(a,start,name,4));if(!Float.isFinite(v))throw new IllegalArgumentException("damage float");return v;}
        float[] v(Attack a,int start,String name) {a.spans.put(name,new Span(p-start,12));float[] v=new float[3];for(int i=0;i<3;i++) {v[i]=Float.intBitsToFloat(n(4));if(!Float.isFinite(v[i]))throw new IllegalArgumentException("damage vector");}return v;}
        boolean bool() {int n=n(1);if(n>1)throw new IllegalArgumentException("bool");return n!=0;}
    }
    private DamageCodec() {}
}