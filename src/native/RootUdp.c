/*
 * 迷你枪战 Root UDP实验后端：直接用内核NFQUEUE接受/替换原IP包，不创建VPN。
 * 仅对本游戏UID的IPv4 UDP加connmark并排队；TCP和DNS解析器本身均不代理。
 * 业务解码位于APK里的Java模块，经随机abstract UNIX socket与本进程同步通信。
 * 单例锁、独立看门狗、fail-open和专用链清理用于限制异常影响；不清空系统表。
 * 编译目标为ARM64静态ELF，不依赖Android上的动态glibc或第三方netfilter库。
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/netfilter.h>
#include <linux/netfilter/nfnetlink.h>
#include <linux/netfilter/nfnetlink_queue.h>
#include <linux/netlink.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define QUEUE 47071
#define OUT_CHAIN "MFROOT01_OUT"
#define IN_CHAIN "MFROOT01_IN"
#define MARK "0x40000000/0x40000000"
#define RUN_DIR "/data/local/tmp/迷你枪战/root-v02"
#define LOCK_FILE RUN_DIR "/backend.lock"
#define MAX_PACKET 65500
#define A_ALIGN(n) (((n)+3u)&~3u)
static volatile sig_atomic_t stopping;
static int nl=-1,ipc=-1,lockfd=-1,heartbeat=-1;
static pid_t guard_pid=-1;
static uint32_t sequence;
static uint64_t inspected,changed,unchanged,idle_ticks;
static int rules_touched;
static void on_signal(int sig) {(void)sig;stopping=1;}
static uint64_t milliseconds(void) {struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);return (uint64_t)t.tv_sec*1000+t.tv_nsec/1000000;}

/* fork+exec固定命令，不把包内容或用户输入拼成shell。 */
static int iptables(const char *const arguments[]) {
    char *argv[40];size_t n=0;argv[n++]="/system/bin/iptables";argv[n++]="-w";argv[n++]="2";argv[n++]="-t";argv[n++]="mangle";
    for(size_t i=0;arguments[i] && n<39;i++) argv[n++]=(char *)arguments[i];
    argv[n]=NULL;
    pid_t pid=fork();if(pid<0) return -1;
    if(pid==0) {int devnull=open("/dev/null",O_WRONLY);if(devnull>=0) {dup2(devnull,STDOUT_FILENO);dup2(devnull,STDERR_FILENO);close(devnull);}execv(argv[0],argv);_exit(127);}
    int status=0;uint64_t deadline=milliseconds()+4000;
    while(1) {
        pid_t result=waitpid(pid,&status,WNOHANG);
        if(result==pid) break;
        if(result<0 && errno!=EINTR) return -1;
        if(heartbeat>=0) {char beat='.';ssize_t sent=write(heartbeat,&beat,1);if(sent<0 && errno!=EAGAIN) heartbeat=-1;}
        if(milliseconds()>=deadline) {kill(pid,SIGKILL);while(waitpid(pid,&status,0)<0 && errno==EINTR) {}return -1;}
        usleep(50000);
    }
    return WIFEXITED(status)?WEXITSTATUS(status):-1;
}
#define IPT(...) iptables((const char *const[]){__VA_ARGS__,NULL})
static int cleanup_rules(void) {
    /* 只删本项目同名跳转和专用链，不flush OUTPUT/INPUT或其他工具的链。 */
    for(int i=0;i<8;i++) if(IPT("-D","OUTPUT","-j",OUT_CHAIN)!=0) break;
    for(int i=0;i<8;i++) if(IPT("-D","INPUT","-j",IN_CHAIN)!=0) break;
    IPT("-F",OUT_CHAIN);IPT("-F",IN_CHAIN);IPT("-X",OUT_CHAIN);IPT("-X",IN_CHAIN);
    int out_status=IPT("-S",OUT_CHAIN),in_status=IPT("-S",IN_CHAIN);
    return out_status==1 && in_status==1?0:-1;
}
static int install_rules(const char *uid) {
    rules_touched=1;
    if(cleanup_rules()!=0) {fprintf(stderr,"cleanup_before_start_failed\n");return -1;}
    if(IPT("-N",OUT_CHAIN) || IPT("-N",IN_CHAIN)) return -1;
    /* 改的是conntrack mark的单个高位，不修改Android用于路由的skb fwmark。 */
    if(IPT("-A",OUT_CHAIN,"-p","udp","-m","owner","--uid-owner",uid,"-j","CONNMARK","--set-xmark",MARK)) return -1;
    if(IPT("-A",OUT_CHAIN,"-p","udp","-m","owner","--uid-owner",uid,"-j","NFQUEUE","--queue-num","47071","--queue-bypass")) return -1;
    if(IPT("-A",IN_CHAIN,"-p","udp","-m","connmark","--mark",MARK,"-j","NFQUEUE","--queue-num","47071","--queue-bypass")) return -1;
    /* 先准备完整链再挂入口；在用户点击启动之前不会调用到这里。 */
    if(IPT("-I","INPUT","1","-j",IN_CHAIN)) return -1;
    if(IPT("-I","OUTPUT","1","-j",OUT_CHAIN)) return -1;
    return 0;
}
static int wait_fd(int fd,short events,int timeout) {
    struct pollfd p={.fd=fd,.events=events};
    int rc;do {rc=poll(&p,1,timeout);} while(rc<0 && errno==EINTR && !stopping);
    if(rc<=0 || (p.revents&(POLLERR|POLLHUP|POLLNVAL))) return -1;
    return (p.revents&events)?0:-1;
}
static int transfer(int fd,void *bytes,size_t length,int writing,int timeout) {
    size_t done=0;uint64_t deadline=milliseconds()+(unsigned)timeout;
    while(done<length && !stopping) {
        uint64_t now=milliseconds();if(now>=deadline || wait_fd(fd,writing?POLLOUT:POLLIN,(int)(deadline-now))) return -1;
        ssize_t n=writing?send(fd,(char *)bytes+done,length-done,MSG_NOSIGNAL):recv(fd,(char *)bytes+done,length-done,0);
        if(n<0 && (errno==EINTR || errno==EAGAIN)) continue;
        if(n<=0) return -1;
        done+=(size_t)n;
    }
    return done==length?0:-1;
}
static int connect_ipc(const char *name) {
    if(strlen(name)>=sizeof(((struct sockaddr_un *)0)->sun_path)-1) return -1;
    int fd=socket(AF_UNIX,SOCK_STREAM|SOCK_CLOEXEC,0);if(fd<0) return -1;
    struct sockaddr_un address={.sun_family=AF_UNIX};memcpy(address.sun_path+1,name,strlen(name));
    if(connect(fd,(struct sockaddr *)&address,(socklen_t)(offsetof(struct sockaddr_un,sun_path)+1+strlen(name)))) {close(fd);return -1;}
    struct ucred credentials;socklen_t size=sizeof(credentials);
    /* 对端必须是普通应用进程；socket随机名不经过网络暴露。APK还会验证本端UID为0。 */
    if(getsockopt(fd,SOL_SOCKET,SO_PEERCRED,&credentials,&size) || credentials.uid<10000) {close(fd);return -1;}
    fcntl(fd,F_SETFL,O_NONBLOCK);return fd;
}
static struct nlmsghdr *message(unsigned char *buffer,uint16_t type,uint16_t flags,uint16_t queue) {
    struct nlmsghdr *h=(struct nlmsghdr *)buffer;memset(buffer,0,NLMSG_SPACE(sizeof(struct nfgenmsg)));
    h->nlmsg_len=NLMSG_LENGTH(sizeof(struct nfgenmsg));h->nlmsg_type=(NFNL_SUBSYS_QUEUE<<8)|type;h->nlmsg_flags=NLM_F_REQUEST|flags;h->nlmsg_seq=++sequence;
    struct nfgenmsg *g=NLMSG_DATA(h);g->nfgen_family=AF_UNSPEC;g->version=NFNETLINK_V0;g->res_id=htons(queue);return h;
}
static void attribute(struct nlmsghdr *h,uint16_t type,const void *data,size_t length) {
    struct nlattr *a=(struct nlattr *)((char *)h+NLMSG_ALIGN(h->nlmsg_len));a->nla_type=type;a->nla_len=(uint16_t)(NLA_HDRLEN+length);
    memcpy((char *)a+NLA_HDRLEN,data,length);size_t padded=A_ALIGN(a->nla_len);memset((char *)a+a->nla_len,0,padded-a->nla_len);h->nlmsg_len=(uint32_t)((char *)a-(char *)h+padded);
}
static int send_message(struct nlmsghdr *h) {
    struct sockaddr_nl kernel={.nl_family=AF_NETLINK};
    ssize_t n=sendto(nl,h,h->nlmsg_len,0,(struct sockaddr *)&kernel,sizeof(kernel));return n==(ssize_t)h->nlmsg_len?0:-1;
}
static int config_ack(struct nlmsghdr *h) {
    uint32_t requested=h->nlmsg_seq;if(send_message(h)) return -1;
    unsigned char buffer[4096];uint64_t deadline=milliseconds()+2000;
    while(milliseconds()<deadline && !stopping) {
        if(wait_fd(nl,POLLIN,2000)) return -1;
        ssize_t size=recv(nl,buffer,sizeof(buffer),0);if(size<0 && errno==EINTR) continue;if(size<=0) return -1;
        int left=(int)size;
        for(struct nlmsghdr *p=(struct nlmsghdr *)buffer;NLMSG_OK(p,left);p=NLMSG_NEXT(p,left)) {
            if(p->nlmsg_type==NLMSG_ERROR && p->nlmsg_seq==requested && p->nlmsg_len>=NLMSG_LENGTH(sizeof(struct nlmsgerr))) {
                int error=((struct nlmsgerr *)NLMSG_DATA(p))->error;
                if(error) {errno=-error;fprintf(stderr,"nfqueue_config_error errno=%d\n",errno);return -1;}
                return 0;
            }
        }
    }
    return -1;
}
static int open_queue(void) {
    nl=socket(AF_NETLINK,SOCK_RAW|SOCK_CLOEXEC,NETLINK_NETFILTER);if(nl<0) return -1;
    struct sockaddr_nl address={.nl_family=AF_NETLINK};if(bind(nl,(struct sockaddr *)&address,sizeof(address))) return -1;
    struct timeval timeout={.tv_sec=2};setsockopt(nl,SOL_SOCKET,SO_SNDTIMEO,&timeout,sizeof(timeout));
    int receive_buffer=4*1024*1024;setsockopt(nl,SOL_SOCKET,SO_RCVBUF,&receive_buffer,sizeof(receive_buffer));
    unsigned char buffer[512];struct nlmsghdr *h=message(buffer,NFQNL_MSG_CONFIG,NLM_F_ACK,QUEUE);
    struct nfqnl_msg_config_cmd cmd={.command=NFQNL_CFG_CMD_BIND,.pf=htons(AF_INET)};
    attribute(h,NFQA_CFG_CMD,&cmd,sizeof(cmd));if(config_ack(h)) return -1;
    h=message(buffer,NFQNL_MSG_CONFIG,NLM_F_ACK,QUEUE);
    struct nfqnl_msg_config_params parameters={.copy_range=htonl(65535),.copy_mode=NFQNL_COPY_PACKET};
    uint32_t maximum=htonl(1024),mask=htonl(NFQA_CFG_F_FAIL_OPEN),flags=mask;
    attribute(h,NFQA_CFG_PARAMS,&parameters,sizeof(parameters));attribute(h,NFQA_CFG_QUEUE_MAXLEN,&maximum,sizeof(maximum));
    attribute(h,NFQA_CFG_MASK,&mask,sizeof(mask));attribute(h,NFQA_CFG_FLAGS,&flags,sizeof(flags));
    if(config_ack(h)) return -1;
    return 0;
}
static int verdict_kind(uint32_t id,const unsigned char *replacement,size_t length,int drop) {
    unsigned char buffer[66000];struct nlmsghdr *h=message(buffer,NFQNL_MSG_VERDICT,0,QUEUE);
    struct nfqnl_msg_verdict_hdr value={.verdict=htonl(drop?NF_DROP:NF_ACCEPT),.id=id};attribute(h,NFQA_VERDICT_HDR,&value,sizeof(value));
    if(replacement && length) attribute(h,NFQA_PAYLOAD,replacement,length);
    return send_message(h);
}
static int verdict(uint32_t id,const unsigned char *replacement,size_t length) {return verdict_kind(id,replacement,length,0);}
/* IPC v2：允许一次回复释放多个先前延迟的NFQUEUE包。只接收确实排队的ID。 */
static uint32_t pending_ids[192];static size_t pending_count;
static int remember(uint32_t id) {
    if(pending_count>=192) return -1;
    for(size_t i=0;i<pending_count;i++) if(pending_ids[i]==id) return -1;
    pending_ids[pending_count++]=id;return 0;
}
static int forget(uint32_t id) {
    for(size_t i=0;i<pending_count;i++) if(pending_ids[i]==id) {pending_ids[i]=pending_ids[--pending_count];return 0;}
    return -1;
}
/* 所有判决仍只允许引用真实待判决ID；空闲事件不分配伪造NFQUEUE条目。 */
static int receive_decisions(void) {
    unsigned char reply[MAX_PACKET];uint32_t response;
    if(transfer(ipc,&response,4,0,500)) return -1;
    uint32_t count=ntohl(response);if(count>192) return -1;
    for(uint32_t i=0;i<count;i++) {
        uint32_t released,encoded_size;unsigned char action;
        if(transfer(ipc,&released,4,0,500) || transfer(ipc,&action,1,0,500) || transfer(ipc,&encoded_size,4,0,500)) return -1;
        size_t size=ntohl(encoded_size);
        if(action>2 || size>MAX_PACKET || (action!=1 && size!=0) || (action==1 && size<28)) return -1;
        if(size && transfer(ipc,reply,size,0,500)) return -1;
        if(forget(released)) {fprintf(stderr,"unknown_pending_id\n");return -1;}
        if(action==1) changed++;else unchanged++;
        if(verdict_kind(released,action==1?reply:NULL,size,action==2)) return -1;
    }
    return 0;
}
/* 定时帧为length=5/kind=2/id=0，仅经本地IPC传输，不写入任何网络socket。 */
static int tick_pending(void) {
    if(!pending_count) return 0;
    uint32_t frame=htonl(5),id=0;unsigned char kind=2;
    if(transfer(ipc,&frame,4,1,500) || transfer(ipc,&kind,1,1,500) || transfer(ipc,&id,4,1,500)) return -1;
    idle_ticks++;
    return receive_decisions();
}
static int handle_packet(struct nlmsghdr *h,int passthrough) {
    if(h->nlmsg_type!=((NFNL_SUBSYS_QUEUE<<8)|NFQNL_MSG_PACKET) || h->nlmsg_len<NLMSG_LENGTH(sizeof(struct nfgenmsg))) return 0;
    int left=(int)h->nlmsg_len-(int)NLMSG_LENGTH(sizeof(struct nfgenmsg));
    unsigned char *pos=(unsigned char *)NLMSG_DATA(h)+NLMSG_ALIGN(sizeof(struct nfgenmsg));
    uint32_t id=0,skb_info=0,captured=0;int have_id=0,hook=-1;const unsigned char *packet=NULL;size_t length=0;
    while(left>=NLA_HDRLEN) {
        struct nlattr *a=(struct nlattr *)pos;if(a->nla_len<NLA_HDRLEN || a->nla_len>left) break;
        size_t n=a->nla_len-NLA_HDRLEN;uint16_t type=a->nla_type&NLA_TYPE_MASK;
        if(type==NFQA_PACKET_HDR && n>=sizeof(struct nfqnl_msg_packet_hdr)) {struct nfqnl_msg_packet_hdr v;memcpy(&v,pos+NLA_HDRLEN,sizeof(v));id=v.packet_id;have_id=1;hook=v.hook;}
        else if(type==NFQA_PAYLOAD) {packet=pos+NLA_HDRLEN;length=n;}
        else if(type==NFQA_SKB_INFO && n==4) {uint32_t v;memcpy(&v,pos+NLA_HDRLEN,4);skb_info=ntohl(v);}
        else if(type==NFQA_CAP_LEN && n==4) {uint32_t v;memcpy(&v,pos+NLA_HDRLEN,4);captured=ntohl(v);}
        size_t advance=A_ALIGN(a->nla_len);if(advance>(size_t)left) break;left-=(int)advance;pos+=advance;
    }
    if(!have_id) {fprintf(stderr,"nfqueue_missing_id\n");return -1;}
    if(passthrough || !packet || length>MAX_PACKET || (captured && captured!=length) || (skb_info&NFQA_SKB_GSO) || (hook!=NF_INET_LOCAL_IN && hook!=NF_INET_LOCAL_OUT)) {unchanged++;return verdict(id,NULL,0);}
    /* CSUMNOTREADY不是坏包：未知流仍原样ACCEPT，替换包由Java完整重算校验和；
       NFQUEUE替换载荷路径将skb校验状态设为CHECKSUM_NONE。GSO则保守不修改。 */
    if(remember(id)) {verdict(id,NULL,0);return -1;}
    uint32_t frame=htonl((uint32_t)length+5);unsigned char direction=hook==NF_INET_LOCAL_OUT?1:0;
    int failed=transfer(ipc,&frame,4,1,500) || transfer(ipc,&direction,1,1,500) || transfer(ipc,&id,4,1,500) || transfer(ipc,(void *)packet,length,1,500);
    inspected++;
    if(failed) {fprintf(stderr,"ipc_v2_timeout_or_closed; dropping_pending_then_cleanup\n");return -1;}
    return receive_decisions();
}
static void drain_queue(void) {
    /* 入口撤销后短时放行已排队的旧包；不能保证SIGKILL瞬间绝对零丢包。 */
    unsigned char buffer[131072];uint64_t deadline=milliseconds()+150;
    while(milliseconds()<deadline) {
        struct pollfd p={.fd=nl,.events=POLLIN};if(poll(&p,1,20)<=0) break;
        ssize_t size=recv(nl,buffer,sizeof(buffer),MSG_DONTWAIT);if(size<=0) break;
        int left=(int)size;for(struct nlmsghdr *h=(struct nlmsghdr *)buffer;NLMSG_OK(h,left);h=NLMSG_NEXT(h,left)) handle_packet(h,1);
    }
}
static int spawn_guard(void) {
    int pipefd[2];if(pipe2(pipefd,O_CLOEXEC|O_NONBLOCK)) return -1;
    guard_pid=fork();if(guard_pid<0) {close(pipefd[0]);close(pipefd[1]);return -1;}
    if(guard_pid==0) {
        close(pipefd[1]);heartbeat=-1;if(nl>=0) close(nl);if(ipc>=0) close(ipc);
        signal(SIGTERM,SIG_IGN);signal(SIGINT,SIG_IGN);
        uint64_t last=milliseconds();int done=0;
        while(!done) {
            struct pollfd p={.fd=pipefd[0],.events=POLLIN};int rc=poll(&p,1,1000);
            if(rc>0) {char b[64];ssize_t n=read(pipefd[0],b,sizeof(b));if(n<=0) break;last=milliseconds();for(ssize_t i=0;i<n;i++) if(b[i]=='Q') done=1;}
            if(milliseconds()-last>8000) {fprintf(stderr,"watchdog_heartbeat_timeout\n");break;}
        }
        int result=cleanup_rules();fprintf(stderr,"watchdog_cleanup=%s\n",result==0?"ok":"failed");
        close(pipefd[0]);close(lockfd);_exit(result?1:0);
    }
    close(pipefd[0]);heartbeat=pipefd[1];return 0;
}
static int emergency_stop(void) {
    int fd=open(LOCK_FILE,O_RDWR|O_CREAT|O_CLOEXEC,0600);if(fd<0) return 1;
    if(flock(fd,LOCK_EX|LOCK_NB)) {
        char value[40]={0};ssize_t read_size=pread(fd,value,sizeof(value)-1,0);pid_t pid=read_size>0?(pid_t)strtol(value,NULL,10):0;
        /* 校验PID仍指向本项目后端，避免锁文件陈旧时杀到其他进程。 */
        if(pid>1) {
            char path[80],cmdline[512]={0};snprintf(path,sizeof(path),"/proc/%ld/cmdline",(long)pid);int f=open(path,O_RDONLY|O_CLOEXEC);
            if(f>=0) {ssize_t n=read(f,cmdline,sizeof(cmdline)-1);close(f);if(n>0 && strstr(cmdline,"mf_root_udp")) kill(pid,SIGTERM);}
        }
        uint64_t end=milliseconds()+5000;int obtained=0;
        while(milliseconds()<end) {if(!flock(fd,LOCK_EX|LOCK_NB)) {obtained=1;break;}usleep(100000);}
        if(!obtained) {fprintf(stderr,"backend_busy; manual_cleanup=%d\n",cleanup_rules());close(fd);return 1;}
    }
    int result=cleanup_rules();fprintf(stderr,"emergency_cleanup=%s\n",result?"failed":"ok");close(fd);return result?1:0;
}
int main(int argc,char **argv) {
    setvbuf(stderr,NULL,_IONBF,0);signal(SIGPIPE,SIG_IGN);signal(SIGTERM,on_signal);signal(SIGINT,on_signal);
    if(geteuid()!=0) {fprintf(stderr,"root_required\n");return 2;}
    mkdir("/data/local/tmp/迷你枪战",0700);mkdir(RUN_DIR,0700);
    if(argc==2 && !strcmp(argv[1],"--stop")) return emergency_stop();
    if(argc!=4 || strcmp(argv[1],"run")) {fprintf(stderr,"usage: mf_root_udp run GAME_UID ABSTRACT_SOCKET | --stop\n");return 2;}
    char *end=NULL;long uid=strtol(argv[2],&end,10);if(!end || *end || uid<10000 || uid>2147483647L || strlen(argv[3])>90) return 2;
    lockfd=open(LOCK_FILE,O_RDWR|O_CREAT|O_CLOEXEC,0600);if(lockfd<0 || flock(lockfd,LOCK_EX|LOCK_NB)) {fprintf(stderr,"backend_already_running_or_lock_failed\n");return 3;}
    char pid[40];int n=snprintf(pid,sizeof(pid),"%ld\n",(long)getpid());if(ftruncate(lockfd,0) || pwrite(lockfd,pid,(size_t)n,0)!=n) return 3;
    ipc=connect_ipc(argv[3]);if(ipc<0) {perror("connect_ipc");close(lockfd);return 4;}
    if(open_queue()) {perror("open_nfqueue");if(nl>=0)close(nl);close(ipc);close(lockfd);return 5;}
    if(spawn_guard()) {perror("spawn_guard");close(nl);close(ipc);close(lockfd);return 6;}
    int result=0;
    if(install_rules(argv[2])) {fprintf(stderr,"iptables_install_failed\n");result=7;}
    else {
        fprintf(stderr,"READY uid=%ld queue=%d mode=ipv4_udp_inline tcp=direct vpn=none\n",uid,QUEUE);
        unsigned char buffer[131072];uint64_t last_beat=0;
        while(!stopping) {
            uint64_t now=milliseconds();if(now-last_beat>=500) {char beat='.';if(write(heartbeat,&beat,1)!=1) {result=8;break;}last_beat=now;}
            struct pollfd fds[2]={{.fd=nl,.events=POLLIN},{.fd=ipc,.events=POLLIN}};int rc=poll(fds,2,pending_count?5:250);
            if(rc<0) {if(errno==EINTR) continue;result=9;break;}
            if(fds[1].revents || (fds[0].revents&(POLLERR|POLLHUP|POLLNVAL))) {result=10;break;}
            if(!(fds[0].revents&POLLIN)) {
                /* 待判决包不依赖后续游戏流量；5ms是调度粒度，不是网络心跳。 */
                if(pending_count && tick_pending()) {fprintf(stderr,"idle_tick_failed; dropping_pending_then_cleanup\n");result=13;break;}
                continue;
            }
            ssize_t bytes=recv(nl,buffer,sizeof(buffer),MSG_TRUNC);if(bytes<0) {if(errno==EINTR) continue;perror("netlink_receive");result=11;break;}
            if(bytes>(ssize_t)sizeof(buffer)) {fprintf(stderr,"netlink_truncated\n");result=12;break;}
            int left=(int)bytes;
            for(struct nlmsghdr *h=(struct nlmsghdr *)buffer;NLMSG_OK(h,left);h=NLMSG_NEXT(h,left)) {
                if(handle_packet(h,result!=0)) result=13;
            }
            if(result) break;
        }
    }
    if(rules_touched && cleanup_rules()) {fprintf(stderr,"parent_cleanup_failed\n");result=14;}
    if(pending_count) fprintf(stderr,"pending_drop_on_exit=%zu\n",pending_count);
    while(pending_count) {uint32_t id=pending_ids[--pending_count];verdict_kind(id,NULL,0,1);}
    drain_queue();close(nl);close(ipc);
    if(heartbeat>=0) {char quit='Q';if(write(heartbeat,&quit,1)!=1) fprintf(stderr,"guard_quit_pipe_closed\n");close(heartbeat);}
    if(guard_pid>0) {int status;while(waitpid(guard_pid,&status,0)<0 && errno==EINTR) {} }
    fprintf(stderr,"STOP inspected=%llu changed=%llu unchanged=%llu idle_ticks=%llu rc=%d\n",(unsigned long long)inspected,(unsigned long long)changed,(unsigned long long)unchanged,(unsigned long long)idle_ticks,result);
    close(lockfd);return result;
}