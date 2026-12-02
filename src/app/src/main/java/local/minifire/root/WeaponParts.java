package local.minifire.root;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 固定APK配件字节编码及冷启动准入表，不做网络请求或游戏调用。
 * ParseWeaponParts(0x1e909a0)每8位取一个唯一号，再由GunCustomiazations查配置ID；
 * 不是bit位开关，也不能把0x9解释为配件1与8。未知值必须拒绝，不能默认为倍率1。
 * 本版仅接入无数值属性、无特殊能力的普通红点与全息镜；不宣称完整配件算法。
 */
final class WeaponParts {
    private static final class Part {
        int unique,item,type,slot;boolean neutral;String name;
        String describe(){return unique+"->"+item+"/"+name+"/"+(neutral?"已证实无数值属性":"未接入");}
    }
    private static volatile Map<Integer,Part> parts=Collections.emptyMap();
    static synchronized void load(InputStream input) throws Exception {
        Map<Integer,Part> next=new HashMap<>();
        try(BufferedReader r=new BufferedReader(new InputStreamReader(input,StandardCharsets.UTF_8))) {
            String line;
            while((line=r.readLine())!=null) {
                if(line.isEmpty()||line.charAt(0)=='#')continue;
                String[] p=line.split("\t",-1);
                if(p.length!=7||!p[6].equals("fixed-apk"))throw new IllegalArgumentException("配件表格式/来源");
                Part a=new Part();a.unique=Integer.parseInt(p[0]);a.item=Integer.parseInt(p[1]);
                a.type=Integer.parseInt(p[2]);a.slot=Integer.parseInt(p[3]);a.name=p[5];
                if(!p[4].equals("0")&&!p[4].equals("1"))throw new IllegalArgumentException("配件准入格式");
                a.neutral=p[4].equals("1");
                if(a.unique<1||a.unique>255||a.item<=0||a.slot<0||a.slot>7||a.name.isEmpty())
                    throw new IllegalArgumentException("配件身份/槽位");
                // 防止资产误标后扩大支持；本次证据仅放行普通红点8与全息9。
                if(a.neutral&&!(a.type==102&&a.slot==1&&
                    ((a.unique==8&&a.item==20102001)||(a.unique==9&&a.item==20102002))))
                    throw new IllegalArgumentException("配件准入越界");
                if(next.put(a.unique,a)!=null)throw new IllegalArgumentException("配件唯一号重复");
            }
        }
        Part holo=next.get(9),red=next.get(8);
        if(holo==null||!holo.neutral||red==null||!red.neutral)throw new IllegalArgumentException("缺少本次已恢复瞄具");
        parts=Collections.unmodifiableMap(next);
    }
    static String rejection(long encoded) {
        if(encoded==0)return null;
        // 原生入口将有符号Int64<1视为空。本工具不把负值当作可用无配件武器。
        if(encoded<0)return "配件编码为负，未覆盖该格式";
        Set<Integer> slots=new HashSet<>();
        Map<Integer,Part> table=parts;
        for(int i=0;i<8;i++) {
            int id=(int)((encoded>>>(i*8))&255);if(id==0)continue;
            Part p=table.get(id);
            if(p==null)return "未知配件唯一号="+id+" 字节="+i;
            if(!slots.add(p.slot))return "配件槽位重复="+p.slot;
            if(!p.neutral)return "配件属性/特殊能力尚未接入="+p.describe();
        }
        return null;
    }
    static String describe(long encoded) {
        if(encoded==0)return "无配件";
        StringBuilder text=new StringBuilder();Map<Integer,Part> table=parts;
        for(int i=0;i<8;i++) {
            int id=(int)((encoded>>>(i*8))&255);if(id==0)continue;
            if(text.length()!=0)text.append(',');
            text.append("byte").append(i).append(':');
            Part p=table.get(id);text.append(p==null?id+"/未知":p.describe());
        }
        return text.toString();
    }
    private WeaponParts() {}
}
