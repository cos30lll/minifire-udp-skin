package local.minifire.root;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** 固定APK离线恢复的枪械/等级配置；运行时不下载、不执行Lua、不从命中伤害反推。 */
final class GunCatalog {
    static final class Gun {
        int item,level,projectile,bullets;
        float body,critical,base;float[] distances,damage;
        float value(double distance) {return value(distance,false);}
        float value(double distance,boolean headAim) {
            // 原生1f931f4～1f93264从最后一条阈值倒序找第一个严格小于距离的区间。
            // 冷启动实验仅使用基础倍率1；配件/属性/特殊模式倍率尚未完全恢复，见说明。
            int at=0;
            for(int i=distances.length-1;i>=0;i--)if(distance>distances[i]) {at=i;break;}
            // 追头使用配置CriticalDamageRate，不使用已失败的固定100或Heart倍率。
            float result=(damage.length==0?base:damage[Math.min(at,damage.length-1)])*(headAim?critical:body);
            if(!(result>0)||!Float.isFinite(result))throw new IllegalArgumentException("配置伤害无效");
            return result;
        }
    }
    private static volatile Map<String,Gun> guns=Collections.emptyMap();
    static synchronized void load(InputStream input) throws Exception {
        Map<String,Gun> next=new HashMap<>();
        try(BufferedReader r=new BufferedReader(new InputStreamReader(input,StandardCharsets.UTF_8))) {
            String line;
            while((line=r.readLine())!=null) {
                if(line.isEmpty()||line.charAt(0)=='#')continue;
                String[] p=line.split("\t",-1);if(p.length!=10)throw new IllegalArgumentException("枪械配置列数");
                Gun g=new Gun();g.item=Integer.parseInt(p[0]);g.level=Integer.parseInt(p[1]);g.body=Float.parseFloat(p[2]);g.base=Float.parseFloat(p[3]);
                g.distances=array(p[4]);g.damage=array(p[5]);g.projectile=Integer.parseInt(p[6]);g.bullets=Integer.parseInt(p[7]);
                if(!p[8].equals("fixed-apk"))throw new IllegalArgumentException("配置来源");
                g.critical=Float.parseFloat(p[9]);
                if(!(g.critical>0)||!Float.isFinite(g.critical))throw new IllegalArgumentException("爆头倍率无效");
                if(next.put(g.item+":"+g.level,g)!=null)throw new IllegalArgumentException("枪械等级重复");
            }
        }
        if(next.isEmpty())throw new IllegalArgumentException("枪械配置为空");
        guns=Collections.unmodifiableMap(next);
    }
    static Gun get(int item,int level) {return guns.get(item+":"+level);}
    private static float[] array(String s) {if(s.isEmpty())return new float[0];String[] a=s.split(",");float[] out=new float[a.length];for(int i=0;i<a.length;i++)out[i]=Float.parseFloat(a[i]);return out;}
    private GunCatalog() {}
}
