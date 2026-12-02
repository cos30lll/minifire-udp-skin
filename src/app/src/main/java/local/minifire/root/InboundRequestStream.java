package local.minifire.root;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;

/**
 * 入站等长字段编辑：逐段立即判决，不把初始大消息扣在NFQUEUE里等整批闭合。
 * 从序号0追踪长度边界；保留原ACE请求编辑，另接入独立的固定长度人物外观编辑器。
 * 外观仅入站，命中开关与外观开关互不绑定；乱序已放行分段禁止追改。
 * 重传复用首次放行结果。无ACK伪造、无边界扫描、无延期内核包、无长度重排。
 */
final class InboundRequestStream {
    private static final class Segment {byte[] original,result;boolean parsed,committed;}
    private static final class Piece {
        final Segment segment;final int inputAt,messageAt,count;
        Piece(Segment segment,int inputAt,int messageAt,int count){this.segment=segment;this.inputAt=inputAt;this.messageAt=messageAt;this.count=count;}
    }
    private final List<Piece> pieces=new ArrayList<>();
    private final LinkedHashMap<Integer,Segment> history=new LinkedHashMap<>();
    private int next,bytes;
    private boolean started,broken;
    private int lengthBytes,lengthValue,batchLeft=-1,countBytes,countValue,messages;
    private int stage,packedBytes,packedCount,packedValue,type,payloadSize,payloadAt;
    private final byte[] named=new byte[9];
    private final SkinEditor skins;
    private SkinEditor.Message skinMessage;
    InboundRequestStream(SkinEditor skins){this.skins=skins;}
    long requests,retransmits,outOfOrder;
    String state="入站逐段等待序号0（不扣包）";
    void reset() {skinMessage=null;pieces.clear();history.clear();next=bytes=0;started=broken=false;lengthBytes=lengthValue=countBytes=countValue=messages=stage=packedBytes=packedCount=packedValue=type=payloadSize=payloadAt=0;batchLeft=-1;requests=retransmits=outOfOrder=0;state="入站逐段等待序号0（不扣包）";}
    boolean blocked(){return broken;}
    int nextSequence(){return next;}
    /** 超时后只停新编辑；必须保留已经放行的可靠序号及其替换字节。 */
    void abandonNewEditing(String reason){
        broken=true;state=reason;pieces.clear();
        // 尚未提交的段可整体回退；已提交的可靠序号必须保留原有替换结果。
        for(Segment s:history.values())if(!s.committed)s.result=s.original;
    }
    boolean spanPending(){return skins.spanPending(skinMessage);}
    /** 返回最新跨包编辑结果并提交；随后任何回写都禁止触及该段。 */
    byte[] commit(byte[] udp){
        int split=split(udp);
        if(split>=0){
            byte[] left=java.util.Arrays.copyOfRange(udp,0,split),right=java.util.Arrays.copyOfRange(udp,split,udp.length);
            byte[] a=left[10]==3?commit(left):null,b=right[10]==3?commit(right):null;
            if(a==null&&b==null)return null;
            byte[] result=java.util.Arrays.copyOfRange(udp,23,udp.length);
            if(a!=null)System.arraycopy(a,0,result,0,a.length);
            if(b!=null)System.arraycopy(b,0,result,split,b.length);
            return result;
        }
        Segment s=history.get(UtpCodec.u16(udp,15));if(s==null)return null;
        s.committed=true;return java.util.Arrays.equals(s.original,s.result)?null:s.result;
    }
    private static int split(byte[] udp){
        for(int at=23;at<=udp.length-13;at++){
            boolean same=true;for(int i=0;i<10;i++)if(udp[at+i]!=udp[i]){same=false;break;}
            if(same&&UtpCodec.completeChunk(udp,0,at)&&UtpCodec.completeChunk(udp,at,udp.length))return at;
        }
        return -1;
    }
    /** 两阶段提交：任何一段已放行/未覆盖时一字节也不改。 */
    private boolean writeSpan(SkinEditor.Message m,int offset,byte[] value){
        int end=offset+value.length,cursor=offset;
        for(Piece piece:pieces){
            int a=Math.max(cursor,piece.messageAt),b=Math.min(end,piece.messageAt+piece.count);
            if(b<=a)continue;
            if(a!=cursor||piece.segment.committed)return false;cursor=b;if(cursor==end)break;
        }
        if(cursor!=end)return false;
        cursor=offset;
        for(Piece piece:pieces){
            int a=Math.max(cursor,piece.messageAt),b=Math.min(end,piece.messageAt+piece.count);
            if(b<=a)continue;
            Segment s=piece.segment;if(s.result==s.original)s.result=s.original.clone();
            System.arraycopy(value,a-offset,s.result,piece.inputAt+a-piece.messageAt,b-a);
            cursor=b;if(cursor==end)break;
        }
        return true;
    }
    private void applySkin(Segment segment,int inputAt,int messageAt,int count,boolean editable){
        if(skinMessage==null)return;
        pieces.add(new Piece(segment,inputAt,messageAt,count));
        skins.apply(skinMessage,segment.original,segment.result,inputAt,messageAt,count,editable,this::writeSpan);
    }
    byte[] feed(byte[] udp,ColdStartState cold,boolean enabled) {
        // 已有实包存在两个完整UTP datagram聚合；必须两侧同token头且批次完整。
        // 不是在未知分段内寻找像长度前缀的字节；分段未闭合时绝不猜切点。
        for(int at=23;at<=udp.length-13;at++) {
            boolean same=true;for(int i=0;i<10;i++)if(udp[at+i]!=udp[i]){same=false;break;}
            if(!same||!UtpCodec.completeChunk(udp,0,at)||!UtpCodec.completeChunk(udp,at,udp.length))continue;
            byte[] left=Arrays.copyOfRange(udp,0,at),right=Arrays.copyOfRange(udp,at,udp.length);
            byte[] a=left[10]==3?feedSingle(left,cold,enabled):null,b=right[10]==3?feedSingle(right,cold,enabled):null;
            if(a==null&&b==null)return null;
            byte[] result=Arrays.copyOfRange(udp,23,udp.length);
            if(a!=null)System.arraycopy(a,0,result,0,a.length);
            if(b!=null)System.arraycopy(b,0,result,at,b.length); // result去掉首块23字节，第二块数据起点仍为at。
            return result;
        }
        return feedSingle(udp,cold,enabled);
    }
    private byte[] feedSingle(byte[] udp,ColdStartState cold,boolean enabled) {
        int seq=UtpCodec.u16(udp,15);byte[] original=Arrays.copyOfRange(udp,23,udp.length);
        Segment previous=history.get(seq);
        if(previous!=null) {
            if(!Arrays.equals(previous.original,original)) {broken=true;state="入站同序号内容冲突，停止新请求编辑";throw new IllegalStateException(state);}
            retransmits++;return Arrays.equals(previous.original,previous.result)?null:previous.result;
        }
        if(broken)return null;
        if(!started) {
            started=true;
            if(seq!=0){broken=true;state="入站首见序号="+seq+"，缺少连接开头，仅透传且不编辑请求";return null;}
        }
        int ahead=(seq-next)&65535;
        if(ahead>=32768) {broken=true;state="入站旧分段超出重传缓存，仅透传停止新编辑";return null;}
        if(ahead>512) {broken=true;state="入站乱序窗口超限，仅透传停止新编辑";return null;}
        Segment segment=new Segment();segment.original=original;segment.result=original;history.put(seq,segment);bytes+=original.length*2;
        if(seq!=next)outOfOrder++;
        // 当前段若顺序到达，可当场编辑；更早已透传的乱序段只补解析，结果不回写。
        while(true) {
            Segment s=history.get(next);if(s==null||s.parsed)break;
            boolean edit=s==segment;
            try {consume(s,cold,edit&&enabled,edit);}
            catch(IllegalArgumentException e) {broken=true;state="入站长度状态不支持："+e.getMessage()+"；停止新编辑";s.result=s.original;break;}
            s.parsed=true;next=(next+1)&65535;
        }
        while(history.size()>4096||bytes>8*1024*1024) {
            Integer first=history.keySet().iterator().next();Segment s=history.get(first);
            if(!s.parsed||!s.committed){broken=true;state="入站解析缓存超限，停止新编辑";break;}
            history.remove(first);bytes-=s.original.length*2;
        }
        if(!broken)state="入站逐段next="+next+" 请求置1="+requests+" 乱序透传="+outOfOrder+" 重传复用="+retransmits+" NFQUEUE待判决=0";
        return Arrays.equals(segment.original,segment.result)?null:segment.result;
    }
    private void consume(Segment segment,ColdStartState cold,boolean enabled,boolean editable) {
        byte[] input=segment.original;
        // 负值表示该消息在更早系统分段中开始；这里只能回写当前段覆盖的完整字段。
        int skinStart=skinMessage!=null?-payloadAt:0;
        for(int at=0;at<input.length;at++) {
            int value=input[at]&255;
            if(batchLeft<0) {
                lengthValue|=value<<(8*lengthBytes++);
                if(lengthBytes==4) {
                    if(lengthValue<2||lengthValue>1024*1024)throw new IllegalArgumentException("batch length="+lengthValue);
                    batchLeft=lengthValue;lengthBytes=lengthValue=0;countBytes=countValue=0;stage=0;
                }
                continue;
            }
            if(batchLeft<=0)throw new IllegalArgumentException("batch boundary");
            batchLeft--;
            if(countBytes<2) {
                countValue|=value<<(8*countBytes++);
                if(countBytes==2){messages=countValue;if(messages>2048)throw new IllegalArgumentException("message count");}
            } else if(stage==0||stage==1) {
                int bits=stage==0?1:2;
                if(packedBytes==0){packedCount=(value&((1<<bits)-1))+1;packedValue=0;}
                packedValue|=value<<(8*packedBytes++);
                if(packedBytes==packedCount) {
                    long unsigned=Integer.toUnsignedLong(packedValue)>>>bits;packedBytes=0;
                    if(unsigned>Integer.MAX_VALUE)throw new IllegalArgumentException("packed overflow");
                    int n=(int)unsigned;
                    if(stage==0){type=((n>>>1)^-(n&1))&255;stage=1;}
                    else {payloadSize=n;payloadAt=0;if(n>batchLeft)throw new IllegalArgumentException("payload boundary");stage=2;
                        skinMessage=skins.begin(type,n);pieces.clear();skinStart=at+1;if(n==0)finishMessage();}
                }
            } else {
                skins.append(skinMessage,payloadAt,value);
                if(type==7&&payloadSize==9) {
                    named[payloadAt]=(byte)value;
                    if(payloadAt==8&&named[0]==4&&UtpCodec.i32(named,3)==ColdStartState.ACE_REQUEST
                            &&(named[7]==0||named[7]==1)&&value==0&&enabled) {
                        if(segment.result==input)segment.result=input.clone();segment.result[at]=1;requests++;cold.sdkRequests++;
                    }
                }
                payloadAt++;
                if(payloadAt==payloadSize){
                    applySkin(segment,Math.max(0,skinStart),Math.max(0,-skinStart),at-Math.max(0,skinStart)+1,editable);
                    skinMessage=null;pieces.clear();finishMessage();
                }
            }
            if(batchLeft==0) {
                if(countBytes!=2||messages!=0||stage!=0||packedBytes!=0)throw new IllegalArgumentException("incomplete batch end");
                batchLeft=-1;
            }
        }
        if(skinMessage!=null&&stage==2&&payloadAt>0)
            applySkin(segment,Math.max(0,skinStart),Math.max(0,-skinStart),input.length-Math.max(0,skinStart),editable);
    }
    private void finishMessage(){if(messages<=0)throw new IllegalArgumentException("too many messages");messages--;stage=0;}
}