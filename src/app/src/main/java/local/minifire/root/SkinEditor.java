package local.minifire.root;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 固定构建的人物外观入站编辑器。只替换 PlayerInfo.AvatarSetting 的132字节序列化值，
 * 保留index、对象归属、物品、武器和所有战斗属性；不创建或发送任何新网络消息。
 * 只接受固定APK有限模式布局与字段长度签名；不能把SDK内存偏移直接作为报文偏移。
 */
final class SkinEditor {
    private static final int DATA=0xac627087, PLAYER=0x4bbc580c;
    private static final int WORLD=0x573f2a82, ROOM=0xab00862f;
    private static final int VALUE_SIZE=132, MAX_MESSAGE=65536;
    private static final class Config {
        final boolean enabled,all;final int preset;final byte[] text;
        Config(boolean enabled,boolean all,int preset,String parts){
            this.enabled=enabled;this.all=all;this.preset=preset;
            text=parts.getBytes(StandardCharsets.US_ASCII);
            if(text.length==0||text.length>125||!parts.matches("[0-9]+(,[0-9]+)*"))throw new IllegalArgumentException("外观部件列表无效");
        }
    }
    static final class Message {
        final int type;final byte[] bytes;
        final Set<Integer> handled=new HashSet<>();
        int filled,holdFrom=-1;boolean inspectedFailure;
        Message(int type,int length){this.type=type;bytes=new byte[length];}
    }
    interface SpanTarget {boolean write(Message message,int offset,byte[] replacement);}
    private static final class ObjectInfo {
        final long owner;final List<AvatarLayouts.Layout> layouts;
        ObjectInfo(long owner,List<AvatarLayouts.Layout> layouts){this.owner=owner;this.layouts=layouts;}
    }
    private static final class Field {
        final int offset,object,index;final long owner;
        Field(int offset,int object,long owner,int index){this.offset=offset;this.object=object;this.owner=owner;this.index=index;}
    }
    private static final class Match {
        final AvatarLayouts.Layout layout;final int end,avatar;final boolean prefix;
        Match(AvatarLayouts.Layout layout,int end,int avatar,boolean prefix){this.layout=layout;this.end=end;this.avatar=avatar;this.prefix=prefix;}
    }
    private final Map<Integer,ObjectInfo> objects=new HashMap<>();
    private final PlayerRoster roster;
    SkinEditor(PlayerRoster roster){this.roster=roster;}
    SkinEditor(){this(null);}
    private Config config=new Config(false,false,50200005,"50000001,50000047,50000048,50000049,50000050,50000051");
    private boolean ownerKnown;private long selfOwner;
    private long observed,edited,unchanged,crossSegment,rejected,scopeSkipped;
    private long spawnEdits,deltaEdits,metadataRecovered,deltaBlocked,spanEdits;
    private int receiptCount;private String receipt="无";
    private String lastBlock="无";
    private String last="等待模式外观同步";

    void configure(boolean enabled,boolean all,int preset,String parts){config=new Config(enabled,all,preset,parts);}
    void reset(){objects.clear();ownerKnown=false;selfOwner=0;observed=edited=unchanged=crossSegment=rejected=scopeSkipped=spawnEdits=deltaEdits=metadataRecovered=deltaBlocked=spanEdits=0;receiptCount=0;receipt="无";lastBlock="无";last="新连接，等待外观同步";}
    String status(){return "人物美化[开="+config.enabled+" 范围="+(config.all?"本机全部人物":"仅自己")+" 套装="+config.preset+" 观察="+observed+" 替换字段="+edited+" 已相同="+unchanged+" 跨段跳过="+crossSegment+" 跨包替换="+spanEdits+" 范围跳过="+scopeSkipped+" 格式拒绝="+rejected+" 初始替换="+spawnEdits+" Delta替换="+deltaEdits+" 元数据回填="+metadataRecovered+" Delta阻断="+deltaBlocked+"] "+last+" 字段回执={"+receipt+"} 最近阻断="+lastBlock;}
    Message begin(int type,int length){return (type==2||type==4||type==8)&&length>0&&length<=MAX_MESSAGE?new Message(type,length):null;}
    void append(Message m,int offset,int value){if(m!=null){m.bytes[offset]=(byte)value;m.filled=offset+1;}}

    /**
     * 常规系统分段立即放行；仅确定有外观正文跨包时由外层有限等待。
     * 完整132字节通过结构准入后，先验证覆盖的所有段尚未提交，再统一写入。
     * 重传字节由外层InboundRequestStream缓存，开关变化不会回退同序号旧载荷。
     */
    boolean spanPending(Message m){return config.enabled&&m!=null&&m.holdFrom>=0;}
    byte[] apply(Message m,byte[] input,byte[] out,int inputAt,int messageAt,int count,boolean editable){
        return apply(m,input,out,inputAt,messageAt,count,editable,null);
    }
    byte[] apply(Message m,byte[] input,byte[] out,int inputAt,int messageAt,int count,boolean editable,SpanTarget target){
        if(m==null||count<=0)return out;
        if(m.inspectedFailure)return out;
        m.holdFrom=-1;
        List<Field> fields=new ArrayList<>();
        try {inspect(m,fields);}catch(IllegalArgumentException e){
            if(m.filled==m.bytes.length){rejected++;m.inspectedFailure=true;lastBlock="type="+m.type+" "+e.getMessage();}
        }
        for(Field f:fields){
            if(f.offset+VALUE_SIZE>m.filled||!m.handled.add(f.offset))continue;
            observed++;
            if(!validAvatar(m.bytes,f.offset)){rejected++;last="外观值不是有效FixedString128，未修改";continue;}
            Config selected=config;
            if(!selected.enabled)continue;
            if(!selected.all&&(!ownerKnown||f.owner!=selfOwner)){scopeSkipped++;continue;}
            boolean spans=f.offset<messageAt||f.offset+VALUE_SIZE>messageAt+count;
            if(!editable||target==null&&spans){crossSegment++;last="完整外观已透传，整字段跳过";continue;}
            int at=inputAt+f.offset-messageAt;
            if(target==null&&(at<0||at>input.length-VALUE_SIZE))throw new IllegalStateException("skin segment mapping");
            // index的四字节保持原样，只更新FixedString的长度、正文和零填充。
            byte[] replacement=Arrays.copyOfRange(m.bytes,f.offset,f.offset+VALUE_SIZE);
            Arrays.fill(replacement,4,VALUE_SIZE,(byte)0);
            replacement[4]=(byte)selected.text.length;replacement[5]=0;
            System.arraycopy(selected.text,0,replacement,6,selected.text.length);
            if(Arrays.equals(replacement,Arrays.copyOfRange(m.bytes,f.offset,f.offset+VALUE_SIZE))){unchanged++;continue;}
            if(target!=null){
                if(!target.write(m,f.offset,replacement)){crossSegment++;last="外观涉及已判决段，整字段跳过";continue;}
                if(spans)spanEdits++;
            }else{
                if(out==input)out=input.clone();
                System.arraycopy(replacement,0,out,at,VALUE_SIZE);
            }
            edited++;
            if(m.type==8)deltaEdits++;else spawnEdits++;
            // 最多6个字段回执；只含外观值，不记录登录凭据/玩家标识，不能冒充渲染成功。
            if(receiptCount++<6){int oldLength=UtpCodec.u16(m.bytes,f.offset+4);
                receipt="type="+m.type+" object="+f.object+" field="+f.index+" offset="+f.offset+" before="+new String(m.bytes,f.offset+6,oldLength,StandardCharsets.US_ASCII)+" after="+new String(selected.text,StandardCharsets.US_ASCII);
            }
            last="已返回"+(m.type==8?"Delta":"Spawn")+"外观 object="+f.object+" "+(ownerKnown&&f.owner==selfOwner?"自己":"其他人物")+" preset="+selected.preset+"（外观效果待实机）";
        }
        return out;
    }
    private void inspect(Message m,List<Field> fields){
        byte[] b=m.bytes;int n=m.filled;
        if(m.type==2){
            if(n<16)return;
            selfOwner=i64(b,0);ownerKnown=true;
            int total=UtpCodec.i32(b,12);if(total<0||total>1024)throw new IllegalArgumentException("批准对象数量");
            int p=16;
            for(int i=0;i<total;i++){int end=spawn(b,n,p,fields,m);if(end<0)return;p=end;}
            if(n==b.length&&p!=n)throw new IllegalArgumentException("批准对象尾部");
        }else if(m.type==4){spawn(b,n,0,fields,m);}
        else if(m.type==8){delta(m,b,n,fields);}
    }
    /** 严格顺序读取对象；Spawn的每字段u16长度不是C#内存偏移。 */
    private int spawn(byte[] b,int n,int start,List<Field> fields,Message context){
        if(start<0||n-start<32)return -1;
        int kind=UtpCodec.i32(b,start+16),object=UtpCodec.u16(b,start);
        long owner=i64(b,start+8);
        for(int i=20;i<=24;i++)if((b[start+i]&255)>1)throw new IllegalArgumentException("对象头布尔值");
        int p=start+32;
        if(b[start+21]!=0)p+=2;
        if(b[start+23]!=0)p+=28;
        if(b[start+24]!=0){if(p>=n)return -1;int latest=b[p]&255;if(latest>1)throw new IllegalArgumentException("父对象标志");p+=1+2*latest;}
        if(b[start+22]!=0)p+=4;
        if(p>n)return -1;
        if(kind!=DATA){
            int count=kind==PLAYER?5:kind==WORLD?0:kind==ROOM?15:-1;
            if(count<0)throw new IllegalArgumentException("未知prefab，不猜后续对象");
            for(int index=0;index<count;index++){if(n-p<2)return -1;int size=UtpCodec.u16(b,p);p+=2;if(size>n-p)return -1;p+=size;}
            return p;
        }
        List<Match> matches=new ArrayList<>();
        for(AvatarLayouts.Layout layout:AvatarLayouts.all()){
            Match m=match(b,n,p,layout);if(m==null)continue;
            // 单对象Spawn完整到达时必须闭合整个消息，防止用短布局解释长布局前缀。
            if(start==0&&n==b.length&&(m.end<0||m.end!=n))continue;
            // 批准消息仍按原Header顺序前进；候选末尾必须是下一已知对象或完整消息尾部。
            if(start!=0&&m.end>=0&&m.end<n&&n-m.end>=32&&!knownHeader(b,m.end))continue;
            if(start!=0&&n==b.length&&(m.end<0||m.end>n))continue;
            matches.add(m);
        }
        if(matches.isEmpty()){
            if(n==b.length)throw new IllegalArgumentException("object="+object+" 模式长度签名不符");
            return -1;
        }
        // 仅候选结构已走到132字节外观且正文实际跨当前包尾时等待；不扣整批初始化。
        if(context!=null){
            int hold=matches.get(0).avatar;boolean crossing=hold>=0&&hold<n&&hold+VALUE_SIZE>n;
            for(Match candidate:matches)if(candidate.avatar!=hold||candidate.layout.avatar!=matches.get(0).layout.avatar)crossing=false;
            if(crossing)context.holdFrom=hold;
        }
        // 只有所有尚可能成立的布局都已经走到同一个外观字段，才允许本段等长替换。
        int avatar=matches.get(0).avatar,index=matches.get(0).layout.avatar,end=matches.get(0).end;
        boolean agreed=matches.get(0).prefix;
        List<AvatarLayouts.Layout> candidates=new ArrayList<>();
        for(Match m:matches){
            candidates.add(m.layout);
            if(!m.prefix||m.avatar!=avatar||m.layout.avatar!=index)agreed=false;
            if(m.end!=end)end=-1;
        }
        if(agreed){
            objects.put(object,new ObjectInfo(owner,candidates));
            if(avatar>=0)fields.add(new Field(avatar,object,owner,index));
        }
        if(end<0&&n==b.length)throw new IllegalArgumentException("object="+object+" 模式边界不唯一");
        return end;
    }
    /** ActivityCollege支持非空列表：原生每项16字节，DynamicIndex不在网络格式内。 */
    private static Match match(byte[] b,int n,int start,AvatarLayouts.Layout layout){
        int p=start,avatar=-1;boolean prefix=false;
        for(int index=0;index<layout.count();index++){
            if(n-p<2)return new Match(layout,-1,avatar,prefix);
            int size=UtpCodec.u16(b,p);p+=2;int expected=layout.sizes[index];
            if(size!=0&&expected>=0&&size!=expected)return null;
            if(size> b.length-p)return null;
            if(index==2&&size!=0){
                if(size<2)return null;
                if(n-p>=2&&size!=2+4*UtpCodec.u16(b,p))return null;
            }
            if(index==41&&size!=0){
                if(size<2)return null;
                // 已校准原生ReadField：u16条目数，每项只写16字节，不含DynamicIndex。
                if(n-p>=2&&size!=2+16*UtpCodec.u16(b,p))return null;
            }
            if(index==layout.avatar){
                if(size!=0&&size!=VALUE_SIZE)return null;
                if(size>n-p)return new Match(layout,-1,p,false);
                if(size!=0&&!validAvatar(b,p))return null;
                avatar=size==VALUE_SIZE?p:-1;prefix=true;
            }
            if(size>n-p)return new Match(layout,-1,avatar,prefix);
            p+=size;
        }
        return new Match(layout,p,avatar,prefix);
    }
    private static boolean knownHeader(byte[] b,int p){
        int kind=UtpCodec.i32(b,p+16);if(kind!=DATA&&kind!=PLAYER&&kind!=WORLD&&kind!=ROOM)return false;
        for(int i=20;i<=24;i++)if((b[p+i]&255)>1)return false;return true;
    }
    private void delta(Message m,byte[] b,int n,List<Field> fields){
        if(n<3||b[2]!=0)return;
        int object=UtpCodec.u16(b,0);ObjectInfo info=objects.get(object);
        if(info==null&&roster!=null){
            // 编辑器的批准消息可能被不支持的前置prefab停止；只读表仍可严格识别DATA根字段。
            // 用其原始创建结构重走相同有限布局准入，不只凭owner或Delta中的132字节猜布局。
            PlayerRoster.CosmeticSource source=roster.cosmeticSource(object);
            if(source!=null){
                try{spawn(source.bytes,source.bytes.length,source.start,new ArrayList<Field>(),null);}
                catch(IllegalArgumentException ignored){/* 未通过布局签名仍不写。 */}
                info=objects.get(object);if(info!=null)metadataRecovered++;
            }
        }
        if(info==null||info.layouts.isEmpty()){if(n==b.length)block(m,object,-1,"对象元数据未覆盖");return;}
        byte[] ready=Arrays.copyOf(b,n);Field consensus=null;boolean ambiguous=false;
        for(AvatarLayouts.Layout layout:info.layouts){
            int p=3,previous=-1;Field found=null;boolean uncertain=false;
            while(n-p>=2){
                int index=UtpCodec.u16(b,p);p+=2;
                if(index<=previous||index>=layout.count())break;previous=index;
                if(index==layout.avatar){
                    if(n-p<VALUE_SIZE){if(p<n)m.holdFrom=m.holdFrom<0?p:Math.min(m.holdFrom,p);uncertain=true;break;}
                    if(validAvatar(b,p))found=new Field(p,object,info.owner,index);
                    break;
                }
                if(index>layout.avatar)break;
                int end;
                try{end=layout.deltaEnd(ready,p,index);}catch(IllegalArgumentException e){uncertain=true;break;}
                if(end<p||end>n){uncertain=true;break;}p=end;
            }
            // 已知唯一布局可直接前进；多候选中未知Reader不能被当成“已排除”而盲选其余布局。
            if(uncertain){ambiguous=true;continue;}
            if(found!=null){
                if(consensus==null)consensus=found;
                else if(consensus.offset!=found.offset||consensus.index!=found.index)ambiguous=true;
            }else ambiguous=true;
        }
        if(consensus!=null&&!ambiguous)fields.add(consensus);
        else if(n==b.length)block(m,object,-1,"无唯一可读外观边界");
    }
    private void block(Message m,int object,int index,String reason){
        // 单条消息仅在完整到达后记一次阻断；外观之后的状态不影响已经完成的外观编辑。
        if(m.filled==m.bytes.length&&!m.inspectedFailure){
            deltaBlocked++;m.inspectedFailure=true;lastBlock="object="+object+" field="+index+" "+reason;
        }
    }
    private static boolean validAvatar(byte[] b,int p){
        int length=UtpCodec.u16(b,p+4);if(length>125)return false;
        if(length==0)return true;
        boolean digit=false;
        for(int i=0;i<length;i++){
            int c=b[p+6+i]&255;
            if(c>='0'&&c<='9')digit=true;
            else if(c==','&&digit)digit=false;else return false;
        }
        return digit;
    }
    private static long i64(byte[] b,int p){return Integer.toUnsignedLong(UtpCodec.i32(b,p))|(Integer.toUnsignedLong(UtpCodec.i32(b,p+4))<<32);}
}