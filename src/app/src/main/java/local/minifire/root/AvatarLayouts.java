package local.minifire.root;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 固定APK原生过滤表生成的有限布局；不从正文搜索外观字符串推断字段号。 */
final class AvatarLayouts {
    static final class Layout {
        final int mode,avatar;final int[] sizes,readers;
        Layout(int mode,int avatar,int[] sizes,int[] readers){this.mode=mode;this.avatar=avatar;this.sizes=sizes;this.readers=readers;}
        int count(){return sizes.length;}
        int deltaEnd(byte[] b,int p,int index){
            int size=sizes[index];
            if(size>=0)return p<=b.length-size?p+size:-1;
            // -2为原生序列化尚未确认的类型；即使Spawn有长度，也不能拿它代替Delta Reader。
            if(size==-2||readers[index]<0)return -1;
            return RosterDeltaReader.end(b,p,readers[index]);
        }
    }
    private static volatile List<Layout> layouts=Collections.emptyList();
    static synchronized void load(InputStream input)throws Exception{
        List<Layout> result=new ArrayList<>();
        try(BufferedReader r=new BufferedReader(new InputStreamReader(input,StandardCharsets.UTF_8))){
            String line;while((line=r.readLine())!=null){
                if(line.isEmpty()||line.startsWith("#"))continue;
                String[] c=line.split("\t",-1);if(c.length!=4)throw new IllegalArgumentException("模式布局列数");
                int mode=Integer.parseInt(c[0]),avatar=Integer.parseInt(c[1]);
                int[] sizes=ints(c[2]),readers=ints(c[3]);
                if(mode<0||mode>17||sizes.length<168||sizes.length>256||readers.length!=sizes.length||avatar<41||avatar>=sizes.length||sizes[avatar]!=132)throw new IllegalArgumentException("模式布局边界");
                for(int size:sizes)if(size< -2||size>4096)throw new IllegalArgumentException("模式字段大小");
                for(Layout old:result)if(old.mode==mode)throw new IllegalArgumentException("模式重复");
                result.add(new Layout(mode,avatar,sizes,readers));
            }
        }
        if(result.size()!=18)throw new IllegalArgumentException("模式布局不完整");
        layouts=Collections.unmodifiableList(result);
    }
    static List<Layout> all(){return layouts;}
    static Layout legacy(){for(Layout l:layouts)if(l.mode==2)return l;return null;}
    private static int[] ints(String text){String[] c=text.split(",");int[] values=new int[c.length];for(int i=0;i<c.length;i++)values[i]=Integer.parseInt(c[i]);return values;}
    private AvatarLayouts(){}
}
