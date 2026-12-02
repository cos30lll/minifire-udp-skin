package local.minifire.root;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 固定APK配置提取的有限人物套装目录；没有任意物品ID输入或网络资源下载。 */
final class SkinCatalog {
    static final class Preset {
        final int id;final String name,parts;
        Preset(int id,String name,String parts){this.id=id;this.name=name;this.parts=parts;}
        @Override public String toString(){return name+"（"+id+"）";}
    }
    private static List<Preset> presets=Collections.emptyList();
    static synchronized void load(InputStream input)throws Exception{
        List<Preset> list=new ArrayList<>();
        try(BufferedReader r=new BufferedReader(new InputStreamReader(input,StandardCharsets.UTF_8))){
            String line;while((line=r.readLine())!=null){
                if(line.isEmpty()||line.startsWith("#"))continue;
                String[] cells=line.split("\t",-1);
                if(cells.length!=3||!cells[2].matches("[0-9]+(,[0-9]+)*")||cells[2].length()>125)throw new IllegalArgumentException("套装格式");
                int id=Integer.parseInt(cells[0]);
                if(id<=0)throw new IllegalArgumentException("套装ID");
                for(Preset old:list)if(old.id==id)throw new IllegalArgumentException("重复套装");
                list.add(new Preset(id,cells[1],cells[2]));
            }
        }
        if(list.isEmpty())throw new IllegalArgumentException("套装目录为空");
        presets=Collections.unmodifiableList(list);
    }
    static synchronized List<Preset> items(){return presets;}
    static synchronized Preset find(int id){
        for(Preset p:presets)if(p.id==id)return p;
        if(presets.isEmpty())throw new IllegalStateException("套装未加载");
        return presets.get(0);
    }
    private SkinCatalog(){}
}