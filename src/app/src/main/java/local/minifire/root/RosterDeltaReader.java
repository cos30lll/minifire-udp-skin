package local.minifire.root;

/**
 * 固定构建的变长网络字段边界读取器。仅消费入站字节，不保存装备、不重写报文。
 * Spawn已有u16长度槽，不能套用这里的NetworkList Delta事件格式；未知字段立即停读。
 */
final class RosterDeltaReader {
    private final byte[] bytes;
    private int position;
    private RosterDeltaReader(byte[] bytes,int position){this.bytes=bytes;this.position=position;}
    private void skip(int count){if(count<0||position<0||position>bytes.length-count)throw new IllegalArgumentException("short roster variable");position+=count;}
    private int u8(){skip(1);return bytes[position-1]&255;}
    private int u16(){int lo=u8();return lo|(u8()<<8);}
    private void flags(int value,int mask){if((value&~mask)!=0)throw new IllegalArgumentException("unknown roster flags");}

    /** 返回已知字段的结束位置；-1表示未恢复的类型，调用方不能搜索后续状态字节。 */
    static int end(byte[] bytes,int position,int index){
        RosterDeltaReader r=new RosterDeltaReader(bytes,position);
        switch(index){
            case 2:case 78:r.list(0);break; // root int列表、EffectedBuffers
            case 41:r.list(11);break; // 学院条目原生Reader/Writer已校准：3个int+2个ushort，16字节
            case 58:r.weapon();break;
            case 59:r.list(1);break;
            case 61:r.pack();break;
            case 62:r.list(2);break;
            // 固定普通模式自己初始化Delta会包含ListTalentData；此前漏读导致在字段63停止。
            // BattleBagTalent Reader RVA0x2425f18，依次读取三个原始int32，不是packed。
            case 63:r.list(10);break;
            case 65:case 66:r.list(9);break;
            case 87:r.skip(132);break; // PlayerAvatarSettingItem：uint+INetworkSerializeByMemcpy NetString128
            case 90:r.list(3);break;
            case 91:r.list(4);break;
            case 92:r.list(5);break;
            case 93:r.list(6);break;
            case 94:r.list(7);break;
            case 95:r.hold();break;
            case 109:r.list(8);break;
            default:return -1;
        }
        return r.position;
    }
    /**
     * NetworkList<int>.ReadDelta RVA0x57491c4及ReadField：事件数u16，事件byte。
     * 0添加、1插入、2按值删除、3按索引删除、4替换、5清空、6全量。
     * 索引是原始int32，不是可靠流packed。这里只消费，绝不调用游戏逻辑。
     */
    private void list(int item){
        int count=u16();if(count>bytes.length-position)throw new IllegalArgumentException("list event count");
        for(int i=0;i<count;i++){
            int event=u8();
            switch(event){
                case 0:case 2:item(item);break;
                case 1:case 4:skip(4);item(item);break;
                case 3:skip(4);break;
                case 5:break;
                case 6:
                    int length=u16();if(length>bytes.length-position)throw new IllegalArgumentException("list field count");
                    for(int j=0;j<length;j++)item(item);
                    break;
                default:throw new IllegalArgumentException("list event");
            }
        }
    }
    private void item(int kind){
        int f;
        switch(kind){
            case 0:skip(4);return;
            case 1:skip(8);return; // PlayerWeaponKillData Reader 0x53ce368：两个uint
            case 2:skip(5);return; // PlayerBattleFuncItem Reader 0x373b698：int+ByteEnum
            case 3:
                // 0x47fe348：Reader实际两处都测试bit2，不能按内存字段顺序重写成bit3。
                f=u8();flags(f,15);if((f&1)!=0)skip(4);if((f&2)!=0)skip(1);if((f&4)!=0)skip(8);return;
            case 4:ammo();return;
            case 5:
                f=u8();flags(f,15);for(int bit=0;bit<4;bit++)if((f&(1<<bit))!=0)packedUint();return;
            case 6:
                // NetEquipDataItem Reader 0x47fe6a8，末尾Gun与Military始终序列化。
                f=u8();flags(f,31);if((f&1)!=0)skip(2);if((f&2)!=0)skip(4);if((f&4)!=0)skip(4);
                if((f&8)!=0)bool();if((f&16)!=0)skip(4);gun();military();return;
            case 7:
                f=u8();flags(f,3);if((f&1)!=0)skip(4);if((f&2)!=0)skip(1);return;
            case 8:skip(2);return;
            case 9:pack();return;
            case 10:skip(12);return;
            // ActivityCollegeData RVA3ac1d38/3ac1ddc：DynamicIndex(+0x10)未序列化，不能skip(20)。
            case 11:skip(16);return;
            default:throw new IllegalArgumentException("unconfirmed list item");
        }
    }
    /** ByteUnpacker.ReadUInt32Packed RVA0x320a3c4；只需精确边界，不与队列packed共用。 */
    private void packedUint(){
        int first=u8();
        if(first<=0xf0)return;
        if(first<=0xf8){skip(1);return;}
        int count=first-0xf7;if(count>4)throw new IllegalArgumentException("packed uint width");skip(count);
    }
    /** NetEquipAmmoItem RVA0x47fd400：存在位/宽度位与两个始终存在的int。 */
    private void ammo(){
        int f=u16();flags(f,0x7fff);
        if((f&1)!=0)skip((f&0x80)!=0?1:(f&0x100)!=0?2:4);
        if((f&2)!=0)skip(1);if((f&4)!=0)skip(1);
        for(int bit=3;bit<=6;bit++)if((f&(1<<bit))!=0)skip((f&(1<<(bit+6)))!=0?1:2);
        skip(8);
    }
    private void bool(){if(u8()>1)throw new IllegalArgumentException("roster bool");}
    private void military(){int f=u8();flags(f,3);if((f&1)!=0)skip(1);if((f&2)!=0)skip(2);}
    private void color(){int f=u8();flags(f,3);if((f&1)!=0)skip(2);if((f&2)!=0)skip(2);}
    private void weapon(){int f=u8();flags(f,1);if((f&1)!=0)skip(4);military();color();}
    /** EquipGunItem RVA0x28a206c；Color/NetUshortArray16在存在位字段之后始终写出。 */
    private void gun(){
        int f=u8();flags(f,127);int[] sizes={1,1,1,8,4,4,4};
        for(int bit=0;bit<sizes.length;bit++)if((f&(1<<bit))!=0)skip(sizes[bit]);
        color();int n=u8();if(n>16)throw new IllegalArgumentException("gun array length");skip(n*2);
    }
    private void hold(){
        skip(10);gun();int f=u8();flags(f,1);if((f&1)!=0)skip(4);military();
    }
    /** PlayerPacakgeItem 0x53ccc54：Slot、ItemID、UniqueID、Disable、BagDisable、Lock。 */
    private void pack(){
        int f=u8();flags(f,63);if((f&1)!=0)skip(2);if((f&2)!=0)skip(4);if((f&4)!=0)skip(4);
        if((f&8)!=0)bool();if((f&16)!=0)skip(1);if((f&32)!=0)bool();gun();military();
    }
    private RosterDeltaReader(){throw new AssertionError();}
}