package local.minifire.root;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * 固定 libtersafe2.so 的 Data2 状态文本检查器，不执行或装载 SDK。
 * 证据：22d9f4～22db28 的格式化链、49cd88 的 IEEE CRC32，以及33条原始样本。
 * 这里只验证格式与校验；不把 CRC 正确当作服务端认证，也不伪造 SDK 内部状态。
 */
final class Data2Codec {
    static boolean valid(byte[] value) {
        if(value==null || value.length!=64) return false;
        for(byte c:value) if(!(c>='0'&&c<='9' || c>='A'&&c<='F')) return false;
        byte[] original=value.clone();
        for(int i=48;i<52;i++) original[i]='0';
        CRC32 crc=new CRC32();crc.update(original);
        String expected=String.format(Locale.ROOT,"%04X",crc.getValue()&65535);
        return new String(value,48,4,StandardCharsets.US_ASCII).equals(expected);
    }
    private Data2Codec() {}
}
