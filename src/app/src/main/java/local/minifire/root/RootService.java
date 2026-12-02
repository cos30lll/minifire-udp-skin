package local.minifire.root;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 用户点击后才申请Root并运行后端；没有VpnService、TUN、游戏附加或自动启动游戏。 */
public final class RootService extends Service {
    public static final String GAME="com.miniworldroyale.sparkgame",STOP="local.minifire.root.STOP";
    private static final String DIRECTORY="/data/local/tmp/迷你枪战/root-v02",BINARY=DIRECTORY+"/mf_root_udp";
    public static volatile RootService active;
    public static volatile String state="未启动";
    public final PacketEngine engine=new PacketEngine();
    private final Object lock=new Object(),logLock=new Object();
    private volatile boolean stopping;
    private volatile Thread worker;
    private volatile LocalServerSocket listener;
    private volatile LocalSocket connection;
    private volatile Thread logReader;
    private volatile boolean ready;
    private long loggedChanges=-1,lastHitLog;
    private String loggedHitState="";
    private PrintWriter log;
    public volatile String lastBackend="尚未启动Root后端";

    @Override public int onStartCommand(Intent intent,int flags,int id) {
        if(intent==null || STOP.equals(intent.getAction())) {stopEverything();return START_NOT_STICKY;}
        synchronized(lock) {if(worker!=null || stopping) return START_NOT_STICKY;active=this;}
        try {
            engine.setHeadAim(getSharedPreferences("aim-settings",MODE_PRIVATE).getBoolean("head",true));
            SkinCatalog.load(getAssets().open("avatar-presets.tsv"));
            AvatarLayouts.load(getAssets().open("avatar-layouts.tsv"));
            android.content.SharedPreferences skin=getSharedPreferences("skin-settings",MODE_PRIVATE);
            SkinCatalog.Preset preset=SkinCatalog.find(skin.getInt("preset",50200005));
            engine.setSkin(skin.getBoolean("enabled",false),skin.getBoolean("all",false),preset.id,preset.parts);
            synchronized(logLock) {log=new PrintWriter(openFileOutput("root-session.log",MODE_PRIVATE),true);}
            NotificationChannel channel=new NotificationChannel("root-udp","Root UDP实验",NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
            PendingIntent stop=PendingIntent.getService(this,2,new Intent(this,RootService.class).setAction(STOP),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            PendingIntent open=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            Notification notification=new Notification.Builder(this,"root-udp").setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("迷你UDP Root实验")
                .setContentText("v0.21-skin 入站人物美化候选；效果待验收").setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder(null,"立即停止",stop).build()).build();
            if(Build.VERSION.SDK_INT>=34) startForeground(22,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(22,notification);
            worker=new Thread(this::runBackend,"root-udp-ipc");worker.start();
        } catch(Exception e) {state="启动失败："+e.getMessage();writeLog("start_error "+e);stopEverything();}
        return START_NOT_STICKY;
    }
    private void runBackend() {
        Process process=null;
        try {
            state="准备后端并等待Root授权";
            GunCatalog.load(getAssets().open("gun-catalog.tsv"));
            WeaponParts.load(getAssets().open("weapon-parts.tsv"));
            int gameUid=getPackageManager().getApplicationInfo(GAME,0).uid;
            File binary=extractBinary(this);
            String socketName="mfroot_"+UUID.randomUUID().toString().replace("-","");
            LocalServerSocket server=new LocalServerSocket(socketName);
            synchronized(lock) {if(stopping) {server.close();return;}listener=server;}
            // 仅在这次用户启动后部署；所有shell变量均为固定路径或经过quote的私有路径。
            String command="umask 077; mkdir -p "+quote(DIRECTORY)+" && cp "+quote(binary.getAbsolutePath())+" "+quote(BINARY+".new")
                +" && chmod 700 "+quote(BINARY+".new")+" && mv "+quote(BINARY+".new")+" "+quote(BINARY)
                +" && exec "+quote(BINARY)+" run "+gameUid+" "+quote(socketName);
            process=new ProcessBuilder("su","-c",command).redirectErrorStream(true).start();
            synchronized(lock) {if(stopping) {server.close();}}
            final Process launched=process;
            logReader=new Thread(()->readBackend(launched,server),"root-udp-log");logReader.start();
            // Root授权可能需要用户确认。超时只关闭本次IPC/进程，不主动删除别人的规则。
            new Thread(()->{
                try {Thread.sleep(120000);if(connection==null && listener==server) server.close();} catch(Exception ignored) {}
            },"root-udp-start-deadline").start();
            LocalSocket socket=server.accept();
            if(socket.getPeerCredentials().getUid()!=0) {socket.close();throw new SecurityException("IPC对端不是Root");}
            synchronized(lock) {if(stopping) {socket.close();return;}connection=socket;listener=null;server.close();}
            // 阻塞读由关闭IPC或后端退出解除，避免空闲超时错误切断会话。
            socket.setSoTimeout(0);
            if(!ready) state="Root后端已连接，等待内核队列及规则就绪";
            writeLog("ipc_connected game_uid="+gameUid+" mode=nfqueue tcp=direct vpn=none version=0.21-skin target_state=bounded-list-delta damage_override=none head_aim="+engine.headAim+" head_part=0 head_subpart=6 cold_head_height=1.35 selection=trajectory-angle sdk_ttl_ms=3500 shot_window_ms=200 aim_hold_ms=25 idle_tick_ms=5");
            DataInputStream input=new DataInputStream(socket.getInputStream());DataOutputStream output=new DataOutputStream(socket.getOutputStream());
            while(!stopping) {
                // 后端空闲时不发业务包，超时继续等待；半帧超时则退出，禁止错位解析。
                int first;
                try {first=input.read();} catch(java.net.SocketTimeoutException e) {continue;}
                if(first<0) break;
                int length=(first<<24)|(input.readUnsignedByte()<<16)|(input.readUnsignedByte()<<8)|input.readUnsignedByte();
                if(length<5 || length>65505) throw new IllegalArgumentException("IPC长度无效");
                int frameKind=input.readUnsignedByte();int packetId=Integer.reverseBytes(input.readInt());
                if(frameKind>2||(frameKind==2&&(length!=5||packetId!=0)))throw new IllegalArgumentException("IPC事件类型无效");
                boolean out=frameKind==1;
                byte[] ip=new byte[length-5];input.readFully(ip);
                // 解码抛错即关闭本次IPC并由后端丢弃待判决包；不能把半提交状态回退成原包。
                java.util.List<PacketEngine.Decision> decisions=frameKind==2?engine.tick(SystemClock.elapsedRealtime()):engine.process(packetId,ip,out,SystemClock.elapsedRealtime());
                output.writeInt(decisions.size());
                for(PacketEngine.Decision decision:decisions) {
                    output.writeInt(Integer.reverseBytes(decision.id));
                    output.writeByte(decision.drop?2:decision.packet==null?0:1);
                    output.writeInt(decision.packet==null?0:decision.packet.length);
                    if(decision.packet!=null)output.write(decision.packet);
                }
                output.flush();
                // 高频路径先判断时间，再构造诊断文本；不在每个UDP包上拼完整状态。
                // 保留累计计数，并用delta汇总本窗口变化，不将每个改包都同步写盘。
                long logNow=SystemClock.elapsedRealtime();
                if(lastHitLog==0||logNow-lastHitLog>=1000) {
                    lastHitLog=logNow;
                    long count=engine.changed.get();String hitState=engine.codec.hitState()+" / "+engine.codec.skinState();
                    if(count!=loggedChanges||!hitState.equals(loggedHitState)) {
                        long delta=loggedChanges<0?count:count-loggedChanges;
                        writeLog("hit_status v021s_rewrite_returned="+count+" delta="+delta+" "+engine.codec.lastChange+" / "+hitState+" / "+engine.codec.reliableState()+" / "+engine.codec.targetDetails());
                        loggedChanges=count;loggedHitState=hitState;
                    }
                }
            }
        } catch(Exception e) {if(!stopping) {state="Root错误："+e.getMessage();writeLog("backend_error "+e);}}
        finally {
            closeIpc();
            if(process!=null) try {
                if(!process.waitFor(15,TimeUnit.SECONDS)) {process.destroy();state="Root错误：后端退出未确认，请应急清理";writeLog("root_process_exit_pending; watchdog_or_manual_cleanup_required");}
                else {
                    int code=process.exitValue();writeLog("root_process_exit="+code);
                    if(code!=0 && (!stopping || code==14)) state="Root错误：后端退出码="+code+"，请导出日志";
                }
                Thread reader=logReader;if(reader!=null) reader.join(1000);
            } catch(InterruptedException e) {Thread.currentThread().interrupt();}
            finishService();
        }
    }
    private void readBackend(Process process,LocalServerSocket server) {
        try(BufferedReader input=new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;while((line=input.readLine())!=null) {
                lastBackend=line;writeLog("native "+line);
                if(line.startsWith("READY ")) {ready=true;if(!stopping) state="Root已运行（无VPN，自动识别）";}
            }
        } catch(Exception e) {writeLog("native_log_error "+e.getClass().getSimpleName());}
        finally {try {server.close();} catch(Exception ignored) {}}
    }
    private void closeIpc() {
        synchronized(lock) {
            engine.setRewrite(false);
            if(connection!=null) {
                try {connection.shutdownInput();} catch(Exception ignored) {}
                try {connection.shutdownOutput();} catch(Exception ignored) {}
                try {connection.close();} catch(Exception ignored) {}connection=null;
            }
            if(listener!=null) {try {listener.close();} catch(Exception ignored) {}listener=null;}
        }
    }
    public void stopEverything() {
        stopping=true;if(!state.startsWith("Root错误") && !state.startsWith("启动失败")) state="正在停止，等待后端撤销本工具规则";closeIpc();
        if(worker==null) finishService();
    }
    private void finishService() {
        synchronized(lock) {
            stopping=true;if(active==this) active=null;
            writeLog("stop observed_out="+engine.outgoing+" in="+engine.incoming+" rewritten_returned="+engine.changed+" skipped="+engine.skipped+" dropped="+engine.dropped+" "+engine.codec.hitState()+" "+engine.codec.reliableState()+" "+engine.codec.skinState());
            synchronized(logLock) {if(log!=null) {log.close();log=null;}}
            if(!state.startsWith("Root错误") && !state.startsWith("启动失败")) state="已停止（规则清理结果见最后后端日志）";
            stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();
        }
    }
    public void setSkin(boolean enabled,boolean all,SkinCatalog.Preset preset){
        engine.setSkin(enabled,all,preset.id,preset.parts);
        writeLog("skin_mode enabled="+enabled+" scope="+(all?"all-local":"self")+" preset="+preset.id+" apply=next-complete-inbound-field restore=rejoin no-outbound-skin-edit");
    }
    public void setHeadAim(boolean enabled) {
        engine.setHeadAim(enabled);
        writeLog("aim_mode head="+enabled+" pending_shots=cancelled reliable_mapping=preserved");
    }
    private void writeLog(String message) {synchronized(logLock) {if(log!=null) log.println(System.currentTimeMillis()+" "+message);}}
    public static String quote(String text) {return "'"+text.replace("'","'\\''")+"'";}
    /** 资产只复制到工具私有目录，执行阶段由su复制至项目专用的/data/local/tmp。 */
    public static File extractBinary(android.content.Context context) throws Exception {
        File binary=new File(context.getFilesDir(),"mf_root_udp.bin");
        try(InputStream input=context.getAssets().open("mf_root_udp");FileOutputStream output=new FileOutputStream(binary)) {
            byte[] buffer=new byte[8192];int n;while((n=input.read(buffer))!=-1) output.write(buffer,0,n);
        }
        return binary;
    }
    /** 仅由用户手动点击“应急清理”调用；不在APK安装或Activity打开时自动执行。 */
    public static String emergencyCleanup(android.content.Context context) throws Exception {
        File binary=extractBinary(context);
        String command="umask 077; mkdir -p "+quote(DIRECTORY)+" && cp "+quote(binary.getAbsolutePath())+" "+quote(BINARY+".stop")
            +" && chmod 700 "+quote(BINARY+".stop")+" && "+quote(BINARY+".stop")+" --stop";
        Process process=new ProcessBuilder("su","-c",command).redirectErrorStream(true).start();
        StringBuilder result=new StringBuilder();
        Thread reader=new Thread(()->{try(BufferedReader input=new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;while((line=input.readLine())!=null) synchronized(result) {result.append(line).append('\n');}
        } catch(Exception ignored) {}},"root-emergency-log");reader.start();
        if(!process.waitFor(120,TimeUnit.SECONDS)) {process.destroy();throw new IllegalStateException("应急清理超时，执行结果未知");}
        reader.join(1000);String text; synchronized(result) {text=result.toString();}
        try(FileOutputStream output=context.openFileOutput("root-session.log",MODE_APPEND)) {output.write(("emergency rc="+process.exitValue()+" "+text).getBytes(java.nio.charset.StandardCharsets.UTF_8));}
        return "应急清理rc="+process.exitValue()+"\n"+text;
    }
    @Override public IBinder onBind(Intent intent) {return null;}
    @Override public void onDestroy() {if(!stopping) stopEverything();super.onDestroy();}
}