package local.minifire.root;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 固定样本的只读队伍表：由 NetPlayerData2.PlayerId/TeamId 与 NetPlayer.PlayerId/NetPlayerId 关联。
 * 不把 objectId、ownerClientId、TeamIndex 或ID连号当作玩家阵营。
 * 初始对象哈希和字段序号只适用于当前APK；不满足完整结构时不产生敌我关系。
 */
public final class PlayerRoster {
    private static final int DATA_PREFAB=0xac627087, PLAYER_PREFAB=0x4bbc580c;
    public static final int DEAD=0x131bfc6a, REBORN=0x3d53b556;
    private static final int[] ROOT_SIZES={1,4,-1,4,8,32,1,4,4,4,1,4,4,32,4,1,4,2,4,1,4,4,2,4,1,4,4,1,32,32,12,12,1,26,1,1,4,32,32,1,1};
    private static final int[] PLAYER_SIZES={8,1,1,2,32};
    public static final class Identity {
        public final int id;
        public final String playerId,team;
        /** null表示未收到明确Status或生死事件，不能当作存活。 */
        public final Boolean alive;
        public final Boolean invincible,offline;
        Identity(int id,String playerId,String team,Boolean alive,Boolean invincible,Boolean offline) {
            this.id=id;this.playerId=playerId;this.team=team;this.alive=alive;this.invincible=invincible;this.offline=offline;
        }
        // 未覆盖模式的null不冒充明确无敌，也不扩大成所有模式的可伤害保证。
        boolean damageable(){return Boolean.TRUE.equals(alive)&&!Boolean.TRUE.equals(invincible)&&!Boolean.TRUE.equals(offline);}
    }
    private static final class Record {
        final int objectId,kind;
        final long owner;
        String playerId="",team="";
        int netId;boolean battleLayout,stateLayout;Integer initialHp,initialMaxHp,initialStatus;
        byte[] cosmeticBytes;int cosmeticStart;
        Boolean initialInvincible,initialOffline;
        Record(int id,int kind,long owner) {objectId=id;this.kind=kind;this.owner=owner;}
    }
    private final Map<Integer,Record> objects=new HashMap<>();
    private static final class Life {
        Boolean event,invincible,offline;long eventOrder,hpOrder,statusOrder;Integer hp,maxHp,status;
    }
    private final Map<Integer,Life> life=new HashMap<>();
    private long order;
    long hpUpdates,deathEvents,rebornEvents,lifeConflicts,stateUpdates,invincibleUpdates,damageDeaths;
    // 名称排序+旧实包完整长度签名确认：Package等嵌套类型不能漏掉，
    // 因而PlayerState为108..115，不是按C#内存声明推算的104等序号。
    // -1在Spawn由显式u16长度跳过；Delta仅使用已恢复的原生Reader边界，未知类型仍停止。
    private static final int[] STATE_PREFIX_SIZES={
        4,-1,-1, 1,-1,-1,-1,1,-1,-1, 1,1,1,1,1,1,1,
        4,4,4,4,-1,1,4,4,1,4,4,4, 1,-1,1,4,-1,-1,-1,-1,-1,-1,
        4,4,4,1,4,4,4,4,4,1,1,1, 2,-1,1,1,1,1,1,6};
    // 固定普通模式实包与原生嵌套字段排序共同确认：42~56为Battle，Hp=47、MaxHp=52。
    // 仅完整长度签名吻合时启用此映射；其他模式不猜状态/血量索引。
    private static final int[] BATTLE_SIZES={2,4,2,4,2,4,4,1,2,2,4,2,4,4,4};
    /** 已验证普通模式数据对象的owner；旧调用契约不变。 */
    Long cosmeticOwner(int object){
        Record r=objects.get(object);
        return r!=null&&r.kind==DATA_PREFAB&&r.battleLayout&&r.stateLayout?Long.valueOf(r.owner):null;
    }
    static final class CosmeticSource {
        final byte[] bytes;final int start;
        CosmeticSource(byte[] bytes,int start){this.bytes=bytes;this.start=start;}
    }
    /** 根41字段与PlayerId已经通过原有只读结构验证，返回原始Header起点，不生成可写偏移。 */
    CosmeticSource cosmeticSource(int object){
        Record r=objects.get(object);
        return r!=null&&r.kind==DATA_PREFAB&&r.cosmeticBytes!=null?new CosmeticSource(r.cosmeticBytes,r.cosmeticStart):null;
    }
    /** 供外观读取器复用同一固定模式布局；不新增生死判定或修改原状态逻辑。 */
    static int cosmeticFieldSize(int index){
        if(index<0)return Integer.MIN_VALUE;
        if(index<ROOT_SIZES.length)return ROOT_SIZES[index];
        if(index==41)return -1;
        if(index<=56)return BATTLE_SIZES[index-42];
        if(index<=115)return STATE_PREFIX_SIZES[index-57];
        return Integer.MIN_VALUE;
    }
    private Life life(int id){Life x=life.get(id);if(x==null){x=new Life();life.put(id,x);}return x;}
    private Boolean alive(Life x) {
        if(x==null)return null;
        // 原生Status=Active(2)与复活事件都是明确生命周期证据。
        // 按入站顺序取新者，避免漏过复活事件后永久锁尸，也避免旧Active复活新尸体。
        Boolean result=x.status!=null&&x.statusOrder>x.eventOrder?Boolean.valueOf(x.status==2):x.event;
        if(Boolean.FALSE.equals(result))return false;
        long generation=Math.max(x.eventOrder,x.statusOrder);
        if(x.hp!=null&&x.hp<=0&&x.hpOrder>=generation)return false;
        return result;
    }
    public String lifeDetail(int id) {
        Life x=life.get(id);if(x==null)return "存活未知";
        Boolean a=alive(x);
        return (a==null?"存活未知":a?"存活":"死亡/零血量")+" event="+x.event+" status="+x.status+" invincible="+x.invincible+" offline="+x.offline+" hp="+x.hp+" max="+x.maxHp;
    }
    String lifeDiagnostics(){return "生死交叉[Hp更新="+hpUpdates+" 死亡事件="+deathEvents+" 复活事件="+rebornEvents+" 冲突="+lifeConflicts+" 状态同步="+stateUpdates+" 无敌同步="+invincibleUpdates+" 广播死亡="+damageDeaths+"]";}
    private void observeHp(int id,int hp,Integer max) {
        if(id<=0||hp<0||hp>1000000||max!=null&&(max<=0||max>1000000))return;
        Life x=life(id);x.hp=hp;if(max!=null)x.maxHp=max;x.hpOrder=++order;hpUpdates++;
        if(Boolean.FALSE.equals(x.event)&&hp>0||Boolean.TRUE.equals(x.event)&&hp==0)lifeConflicts++;
    }
    /** 只发布唯一owner+playerId关联，初始数据延后到玩家对象到达再发布一次。 */
    private int linkedPlayer(Record data) {
        int match=0;
        for(Record player:objects.values())if(player.kind==PLAYER_PREFAB&&player.owner==data.owner&&player.playerId.equals(data.playerId)) {
            if(match!=0&&match!=player.netId)return 0;match=player.netId;
        }
        return match;
    }
    private void observeState(int id,Integer status,Boolean invincible,Boolean offline) {
        if(id<=0)return;Life x=life(id);
        if(status!=null){x.status=status;x.statusOrder=++order;stateUpdates++;}
        if(invincible!=null){x.invincible=invincible;invincibleUpdates++;}
        if(offline!=null)x.offline=offline;
    }
    private void publishInitial() {
        for(Record data:objects.values())if(data.kind==DATA_PREFAB) {
            int id=linkedPlayer(data);if(id==0)continue;
            if(data.initialStatus!=null||data.initialInvincible!=null||data.initialOffline!=null) {
                observeState(id,data.initialStatus,data.initialInvincible,data.initialOffline);
                data.initialStatus=null;data.initialInvincible=data.initialOffline=null;
            }
            // 同一初始化同时给出Status和Hp时，零血量必须覆盖Active，不能因发布顺序被旧代规则忽略。
            if(data.initialHp!=null){observeHp(id,data.initialHp,data.initialMaxHp);data.initialHp=data.initialMaxHp=null;}
        }
    }
    /** 服务端广播明确判死即可停选，不等后续PlayerDead或Hp到达；不从final推算血量。 */
    void observeDamageResult(byte[] body) {
        try {
            DamageCodec.Attack a=DamageCodec.readServer(body);
            if(a.hasResult&&a.resultDead&&a.victim>0) {
                Life x=life(a.victim);x.event=false;x.eventOrder=++order;damageDeaths++;
            }
        } catch(IllegalArgumentException ignored) { /* 未覆盖格式保留原流量，不猜死亡状态。 */ }
    }
    public int matchedObjects;
    public void clear() {objects.clear();life.clear();order=hpUpdates=deathEvents=rebornEvents=lifeConflicts=stateUpdates=invincibleUpdates=damageDeaths=0;matchedObjects=0;}

    /** 创建消息起点固定；连接批准含多个对象，仅接受严格验证过的已知HeaderData+根字段。 */
    public void observeMessage(int type,byte[] payload) {
        if(type==4) {
            observeSpawn(payload,0);
        } else if(type==2) {
            for(int at=16;at+4<=payload.length;at++) {
                int hash=le32(payload,at);
                if(hash==DATA_PREFAB || hash==PLAYER_PREFAB) observeSpawn(payload,at-16);
            }
        } else if(type==8) observeDelta(payload);
    }
    private void observeSpawn(byte[] b,int start) {
        try {
            if(start<0 || start+32>b.length) return;
            int kind=le32(b,start+16);
            if(kind!=DATA_PREFAB && kind!=PLAYER_PREFAB) return;
            for(int i=20;i<=24;i++) if((b[start+i]&255)>1) return;
            int object=le16(b,start);
            long owner=le64(b,start+8);
            int pos=start+32;
            if(b[start+21]!=0) pos+=2;
            if(b[start+23]!=0) pos+=28;
            if(b[start+24]!=0) {
                require(b,pos,1);
                int latest=b[pos++]&255;
                if(latest>1) return;
                if(latest!=0) pos+=2;
            }
            if(b[start+22]!=0) pos+=4;
            int[] sizes=kind==DATA_PREFAB?ROOT_SIZES:PLAYER_SIZES;
            byte[][] values=new byte[sizes.length][];
            for(int i=0;i<sizes.length;i++) {
                require(b,pos,2);int n=le16(b,pos);pos+=2;
                require(b,pos,n);
                if(n!=0 && sizes[i]>=0 && n!=sizes[i]) return;
                if(n!=0 && sizes[i]==-1 && (n<2 || n!=2+4*le16(b,pos))) return;
                values[i]=Arrays.copyOfRange(b,pos,pos+n);pos+=n;
            }
            Record record=new Record(object,kind,owner);
            if(kind==DATA_PREFAB) {
                record.playerId=fixedString(values[28]);record.team=fixedString(values[38]);
                if(record.playerId.isEmpty()) return;
                record.cosmeticBytes=b;record.cosmeticStart=start;
                // 根41字段已闭合后，只探测本次已确认的Battle前缀，失败不影响身份表。
                try {
                    int cursor=pos;byte[][] extra=new byte[16][];
                    for(int k=0;k<16;k++) {
                        require(b,cursor,2);int length=le16(b,cursor);cursor+=2;require(b,cursor,length);
                        if(k==0) {if(length!=2||le16(b,cursor)!=0)throw new IllegalArgumentException("ActivityCollege非空，模式未覆盖");}
                        else if(length!=0&&length!=BATTLE_SIZES[k-1])throw new IllegalArgumentException("Battle长度签名");
                        extra[k]=Arrays.copyOfRange(b,cursor,cursor+length);cursor+=length;
                    }
                    // 布局由完整长度签名确认，不再因某个目标初始化Hp/Max为零或权限空槽而禁用全部状态。
                    record.battleLayout=true;
                    if(extra[6].length==4) {
                        int hp=le32(extra[6],0);
                        if(hp>=0&&hp<=1000000)record.initialHp=hp;
                    }
                    if(extra[11].length==4) {
                        int max=le32(extra[11],0);
                        if(max>0&&max<=1000000)record.initialMaxHp=max;
                    }
                    {
                        // 必须核对57..115整个前缀，不按终点布尔值的偶然相似套索引。
                        int stateCursor=cursor;byte[][] stateValues=new byte[STATE_PREFIX_SIZES.length][];
                        try {
                            for(int k=0;k<STATE_PREFIX_SIZES.length;k++) {
                                require(b,stateCursor,2);int n=le16(b,stateCursor);stateCursor+=2;require(b,stateCursor,n);
                                if(n>16384||n!=0&&STATE_PREFIX_SIZES[k]>=0&&n!=STATE_PREFIX_SIZES[k])throw new IllegalArgumentException("状态前缀长度");
                                stateValues[k]=Arrays.copyOfRange(b,stateCursor,stateCursor+n);stateCursor+=n;
                            }
                            require(stateValues[111-57],0,1);require(stateValues[113-57],0,1);require(stateValues[114-57],0,1);
                            int status=stateValues[114-57][0]&255,inv=stateValues[111-57][0]&255,off=stateValues[113-57][0]&255;
                            if(status>3||inv>1||off>1)throw new IllegalArgumentException("状态范围");
                            record.stateLayout=true;record.initialStatus=status;record.initialInvincible=inv!=0;record.initialOffline=off!=0;
                        } catch(IllegalArgumentException ignored) { /* 其他模式保持旧生死事件链，不硬套索引。 */ }
                    }
                } catch(IllegalArgumentException ignored) { /* 其他模式不以相同数字硬套Hp。 */ }
            } else {
                record.playerId=fixedString(values[4]);
                if(values[3].length!=2 || values[0].length!=8 || le64(values[0],0)!=owner) return;
                record.netId=le16(values[3],0);
                if(record.playerId.isEmpty() || record.netId==0) return;
            }
            Record old=objects.get(object);
            if(old!=null && !old.playerId.equals(record.playerId) && old.netId!=0) life.remove(old.netId);
            objects.put(object,record);matchedObjects++;
            publishInitial();
        } catch(IllegalArgumentException ignored) {
            // 只读候选失败不生成关系，也不影响原报文转发。
        }
    }

    /**
     * 该构建关闭长度安全时，Delta为object:u16/behaviour:u8，然后按序号写字段值。
     * 已知可变长字段按原生Reader前进；保留此前已确认字段，未知类型不盲跳。
     */
    private void observeDelta(byte[] b) {
        if(b.length<5 || b[2]!=0) return;
        Record old=objects.get(le16(b,0));
        if(old==null) return;
        int[] sizes=old.kind==DATA_PREFAB?ROOT_SIZES:PLAYER_SIZES;
        int pos=3,previous=-1;
        String playerId=old.playerId,team=old.team;
        int netId=old.netId;
        boolean changed=false;Integer hp=null,maxHp=null,status=null;Boolean invincible=null,offline=null;
        try {
            while(pos+2<=b.length) {
                int index=le16(b,pos);pos+=2;
                if(index<=previous)break;
                previous=index;
                int size;
                if(index<sizes.length)size=sizes[index];
                else if(old.kind==DATA_PREFAB&&old.battleLayout&&index==41)size=-1;
                else if(old.kind==DATA_PREFAB&&old.battleLayout&&index>=42&&index<=56)size=BATTLE_SIZES[index-42];
                else if(old.kind==DATA_PREFAB&&old.stateLayout&&index>=57&&index<=115)size=STATE_PREFIX_SIZES[index-57];
                else break; // 未确认/可变长字段不猜大小，不越过它去找Hp。

                if(size<0) {
                    // 不能把Spawn的长度槽当Delta长度，也不能在列表内容中搜索111/114。
                    // 未覆盖/截断只停止本次前进，不丢弃此前已经完整读出的Hp等前缀。
                    if(old.kind!=DATA_PREFAB)break;
                    int end;
                    try{end=RosterDeltaReader.end(b,pos,index);}catch(IllegalArgumentException unknown){break;}
                    if(end<pos)break;
                    pos=end;continue;
                }
                require(b,pos,size);
                if(old.kind==DATA_PREFAB && (index==28 || index==38)) {
                    String s=fixedString(Arrays.copyOfRange(b,pos,pos+size));
                    if(index==28) playerId=s;else team=s;
                    changed=true;
                } else if(old.kind==PLAYER_PREFAB && index==3) {netId=le16(b,pos);changed=true;}
                else if(old.kind==PLAYER_PREFAB && index==4) {playerId=fixedString(Arrays.copyOfRange(b,pos,pos+size));changed=true;}
                if(old.kind==DATA_PREFAB&&old.battleLayout) {
                    if(index==47)hp=le32(b,pos);else if(index==52)maxHp=le32(b,pos);
                }
                if(old.kind==DATA_PREFAB&&old.stateLayout) {
                    if(index==111||index==113){int v=b[pos]&255;if(v>1)throw new IllegalArgumentException("状态布尔值");if(index==111)invincible=v!=0;else offline=v!=0;}
                    else if(index==114){status=b[pos]&255;if(status>3)throw new IllegalArgumentException("状态枚举");}
                }
                pos+=size;
            }
            if(status!=null||invincible!=null||offline!=null) {
                int match=linkedPlayer(old);
                if(match!=0)observeState(match,status,invincible,offline);
                else {if(status!=null)old.initialStatus=status;if(invincible!=null)old.initialInvincible=invincible;if(offline!=null)old.initialOffline=offline;}
            }
            // 同一Delta中Status与Hp属于同一个状态快照，先发布生命周期，再让本次零Hp生效。
            if(hp!=null) {
                int match=linkedPlayer(old);
                if(match!=0)observeHp(match,hp,maxHp);
                else {old.initialHp=hp;if(maxHp!=null)old.initialMaxHp=maxHp;}
            }
            if(changed && !playerId.isEmpty()) {
                Record record=new Record(old.objectId,old.kind,old.owner);
                record.cosmeticBytes=old.cosmeticBytes;record.cosmeticStart=old.cosmeticStart;
                record.playerId=playerId;record.team=team;record.netId=netId;record.battleLayout=old.battleLayout;record.stateLayout=old.stateLayout;
                record.initialHp=old.initialHp;record.initialMaxHp=old.initialMaxHp;
                record.initialStatus=old.initialStatus;record.initialInvincible=old.initialInvincible;record.initialOffline=old.initialOffline;
                objects.put(record.objectId,record);publishInitial();
            }
        } catch(IllegalArgumentException ignored) {}
    }
    public void observeLife(int hash,byte[] body) {
        if(hash==REBORN && body.length==19) {
            int id=le16(body,0);
            // 必须是格式完整且数值有限的原生复活消息。
            for(int at=2;at<18;at+=4) if(!Float.isFinite(Float.intBitsToFloat(le32(body,at)))) return;
            if((body[18]&255)>1) return;
            Life x=life(id);x.event=true;x.eventOrder=++order;rebornEvents++;
        } else if(hash==DEAD && body.length>=6) {
            // reader先读uint32存在位，bit0控制DeaderNetPlayerId:u16，非对象内存偏移。
            int flags=le32(body,0);
            if((flags&1)!=0) {Life x=life(le16(body,4));x.event=false;x.eventOrder=++order;deathEvents++;}
        }
    }
    public Identity get(int netId) {
        Record player=null;
        for(Record record:objects.values()) if(record.kind==PLAYER_PREFAB && record.netId==netId) {
            if(player!=null && !player.playerId.equals(record.playerId)) return null;
            player=record;
        }
        if(player==null) return null;
        String team=null;
        for(Record data:objects.values()) if(data.kind==DATA_PREFAB && data.owner==player.owner && data.playerId.equals(player.playerId)) {
            if(team!=null && !team.equals(data.team)) return null;
            team=data.team;
        }
        if(team==null || team.isEmpty()) return null;
        Life x=life.get(netId);
        return new Identity(netId,player.playerId,team,alive(x),x==null?null:x.invincible,x==null?null:x.offline);
    }
    public List<Identity> snapshot() {
        List<Identity> result=new ArrayList<>();
        for(Record r:objects.values()) if(r.kind==PLAYER_PREFAB) {Identity id=get(r.netId);if(id!=null) result.add(id);}
        result.sort((a,b)->Integer.compare(a.id,b.id));return result;
    }
    public String relation(int self,int other) {
        if(self==other && self!=0) return "自己";
        Identity a=get(self),b=get(other);
        if(a==null || b==null) return "阵营未知";
        return a.team.equals(b.team)?"队友":"敌方";
    }
    private static String fixedString(byte[] value) {
        if(value.length==0) return "";
        if(value.length!=32) throw new IllegalArgumentException("NetString size");
        int size=le16(value,0);
        if(size>29) throw new IllegalArgumentException("NetString capacity");
        try {return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value,2,size)).toString();}
        catch(Exception e) {throw new IllegalArgumentException("NetString encoding");}
    }
    private static void require(byte[] b,int p,int n) {if(p<0 || n<0 || p>b.length-n) throw new IllegalArgumentException("short roster");}
    private static int le16(byte[] b,int p) {return (b[p]&255)|((b[p+1]&255)<<8);}
    private static int le32(byte[] b,int p) {return le16(b,p)|(le16(b,p+2)<<16);}
    private static long le64(byte[] b,int p) {return (le32(b,p)&0xffffffffL)|((long)le32(b,p+4)<<32);}
}