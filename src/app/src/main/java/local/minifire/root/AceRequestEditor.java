package local.minifire.root;

/**
 * 仅在完整入站可靠批次中把已存在ACE请求的NeedTakeData2从0置1；长度、序号和ACK不变。
 * 客户端随后使用原生fetchAceData2Raw取值；不本地伪造SDK、不额外连网、不自己发送请求。
 * 必须通过ReliableEditor缓存重传；暂停后已编辑序号仍保持原字节，停止需重进对局。
 */
final class AceRequestEditor {
    static byte[] transform(byte[] queue,ColdStartState state,boolean enabled) {
        int p=0;byte[] next=queue;long changed=0;
        while(p<queue.length) {
            require(queue,p,4);int length=UtpCodec.i32(queue,p);p+=4;require(queue,p,length);
            int end=p+length;require(queue,p,2);int count=UtpCodec.u16(queue,p);p+=2;
            if(count>2048)throw new IllegalArgumentException("ACE batch count");
            for(int i=0;i<count;i++) {
                int[] a=packed(queue,p,1);p=a[1];int type=((a[0]>>>1)^-(a[0]&1))&255;
                a=packed(queue,p,2);p=a[1];int n=a[0];require(queue,p,n);if(p+n>end)throw new IllegalArgumentException("ACE message boundary");
                if(enabled&&type==7&&n==9&&queue[p]==4&&UtpCodec.i32(queue,p+3)==ColdStartState.ACE_REQUEST
                        &&(queue[p+7]==0||queue[p+7]==1)&&queue[p+8]==0) {
                    if(next==queue)next=queue.clone();next[p+8]=1;changed++;
                }
                p+=n;
            }
            if(p!=end)throw new IllegalArgumentException("ACE batch trailing");
        }
        state.sdkRequests+=changed;return next;
    }
    private static int[] packed(byte[] b,int p,int bits) {
        require(b,p,1);int n=(b[p]&((1<<bits)-1))+1;require(b,p,n);long v=0;
        for(int i=0;i<n;i++)v|=(long)(b[p+i]&255)<<(8*i);v>>>=bits;
        if(v>Integer.MAX_VALUE)throw new IllegalArgumentException("ACE packed overflow");return new int[]{(int)v,p+n};
    }
    private static void require(byte[] b,int p,int n) {if(n<0||p<0||p>b.length-n)throw new IllegalArgumentException("ACE short queue");}
    private AceRequestEditor() {}
}