#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "hev-socks5-tunnel.h"
#include "lwip/init.h"
#include "lwip/ip.h"
#include "lwip/priv/tcp_priv.h"
#include "lwip/tcp.h"
#include "zeptun.h"

extern bool zeptun_is_ready(Zeptun *);

enum { mtu = 1280, test_port = 9000, payload_chunk = 16384, max_flows = 16 };
static unsigned char payload[max_flows][payload_chunk];
static size_t amount;
static unsigned flow_count = 1;
static const char *direction;
static bool upload, mixed;
static unsigned peer_pause_us;
static unsigned socks_pause_us;
static bool app_buffers;
static int engine_fd, socks_fd, socks_port;
static Zeptun *zeptun;

static double seconds(clockid_t clock) {
    struct timespec ts;
    assert(clock_gettime(clock, &ts) == 0);
    return ts.tv_sec + ts.tv_nsec / 1e9;
}

static void transfer(int fd, void *data, size_t size, bool send_data) {
    unsigned char *buffer = data;
    while (size) {
        ssize_t n = send_data ? write(fd, buffer, size) : read(fd, buffer, size);
        if (n <= 0) {
            int error = errno;
            fprintf(stderr, "SOCKS fd=%d %s remaining=%zu result=%zd errno=%d\n",
                    fd, send_data ? "write" : "read", size, n, n < 0 ? error : 0);
        }
        assert(n > 0);
        buffer += n;
        size -= n;
    }
}

static bool sends_upload(unsigned flow) {
    return upload || (mixed && flow % 2 != 0);
}

static void *socks_stream(void *opaque) {
    int fd = *(int *)opaque;
    const struct timeval timeout = { .tv_sec = 12 };
    assert(setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout) == 0);
    assert(setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout) == 0);

    unsigned char input[256];
    unsigned char greeting[] = {5, 0};
    unsigned char success[] = {5, 0, 0, 1, 127, 0, 0, 1, 0, 0};
    transfer(fd, input, 2, false);
    assert(input[0] == 5 && input[1] > 0);
    transfer(fd, input, input[1], false);
    transfer(fd, greeting, sizeof greeting, true);
    transfer(fd, input, 10, false);
    assert(input[0] == 5 && input[1] == 1 && input[3] == 1);
    assert(input[4] == 198 && input[5] == 18 && input[6] == 0 && input[7] == 2);
    unsigned port = input[8] << 8 | input[9];
    assert(port >= test_port && port - test_port < flow_count);
    unsigned flow = port - test_port;
    transfer(fd, success, sizeof success, true);

    unsigned char received[payload_chunk];
    for (size_t offset = 0; offset < amount;) {
        size_t n = amount - offset < payload_chunk ? amount - offset : payload_chunk;
        if (socks_pause_us) usleep(socks_pause_us);
        if (sends_upload(flow)) {
            transfer(fd, received, n, false);
            assert(memcmp(received, payload[flow], n) == 0);
        } else {
            transfer(fd, payload[flow], n, true);
        }
        offset += n;
    }
    unsigned char confirmed = 0x5a;
    if (sends_upload(flow)) transfer(fd, &confirmed, 1, true);
    close(fd);
    return NULL;
}

static void *socks_server(void *unused) {
    (void)unused;
    pthread_t workers[max_flows];
    int sockets[max_flows];
    for (unsigned i = 0; i < flow_count; i++) {
        sockets[i] = accept(socks_fd, NULL, NULL);
        assert(sockets[i] >= 0);
        assert(pthread_create(&workers[i], NULL, socks_stream, &sockets[i]) == 0);
    }
    for (unsigned i = 0; i < flow_count; i++) assert(pthread_join(workers[i], NULL) == 0);
    return NULL;
}

struct peer {
    int fd;
    unsigned backpressure, completed;
};

struct client {
    struct peer *peer;
    struct tcp_pcb *pcb;
    size_t submitted, received;
    unsigned flow;
    bool connected, complete;
};

static err_t emit(struct netif *iface, struct pbuf *p, const ip4_addr_t *dest) {
    (void)dest;
    struct peer *peer = iface->state;
    unsigned char packet[mtu];
    assert(p->tot_len <= sizeof packet);
    assert(pbuf_copy_partial(p, packet, p->tot_len, 0) == p->tot_len);
    ssize_t n = send(peer->fd, packet, p->tot_len, MSG_DONTWAIT);
    if (n == -1 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
        peer->backpressure++;
        return ERR_MEM;
    }
    assert(n == p->tot_len);
    return ERR_OK;
}

static err_t init_interface(struct netif *iface) {
    iface->name[0] = 'b';
    iface->name[1] = 't';
    iface->mtu = mtu;
    iface->output = emit;
    return ERR_OK;
}

static err_t received(void *arg, struct tcp_pcb *pcb, struct pbuf *p, err_t error) {
    struct client *client = arg;
    assert(error == ERR_OK);
    if (!p) {
        assert(client->complete);
        return ERR_OK;
    }
    tcp_recved(pcb, p->tot_len);
    assert(!client->complete);
    if (sends_upload(client->flow)) {
        assert(p->tot_len == 1 && pbuf_get_at(p, 0) == 0x5a);
        assert(client->submitted == amount);
        client->complete = true;
    } else {
        for (struct pbuf *part = p; part != NULL; part = part->next) {
            const unsigned char *bytes = part->payload;
            size_t remaining = part->len;
            while (remaining > 0) {
                size_t offset = client->received % payload_chunk;
                size_t n = payload_chunk - offset;
                if (n > remaining) n = remaining;
                assert(n <= amount - client->received);
                assert(memcmp(bytes, payload[client->flow] + offset, n) == 0);
                bytes += n;
                client->received += n;
                remaining -= n;
            }
        }
        client->complete = client->received == amount;
    }
    if (client->complete) client->peer->completed++;
    pbuf_free(p);
    return ERR_OK;
}

static err_t connected(void *arg, struct tcp_pcb *pcb, err_t error) {
    struct client *client = arg;
    assert(error == ERR_OK);
    client->connected = true;
    tcp_recv(pcb, received);
    return ERR_OK;
}

static void fill_upload(struct client *client) {
    while (client->submitted < amount) {
        size_t offset = client->submitted % payload_chunk;
        size_t n = tcp_sndbuf(client->pcb);
        if (n > payload_chunk - offset) n = payload_chunk - offset;
        if (n > amount - client->submitted) n = amount - client->submitted;
        if (!n) break;
        err_t result = tcp_write(client->pcb, payload[client->flow] + offset, n, TCP_WRITE_FLAG_COPY);
        if (result == ERR_MEM) break;
        assert(result == ERR_OK);
        client->submitted += n;
    }
    (void)tcp_output(client->pcb);
}

static void benchmark_peer(int fd, const char *backend) {
    struct peer peer = { .fd = fd };
    struct client clients[max_flows] = {0};
    struct netif iface;
    ip4_addr_t source, mask, gateway;
    ip_addr_t destination;
    IP4_ADDR(&source, 198, 18, 0, 1);
    IP4_ADDR(&mask, 255, 255, 255, 0);
    IP4_ADDR(&gateway, 0, 0, 0, 0);
    IP_ADDR4(&destination, 198, 18, 0, 2);
    lwip_init();
    assert(netif_add(&iface, &source, &mask, &gateway, &peer, init_interface, ip_input));
    netif_set_default(&iface);
    netif_set_link_up(&iface);
    netif_set_up(&iface);
    double start = seconds(CLOCK_MONOTONIC);
    double next_timer = start + 0.25;
    for (unsigned i = 0; i < flow_count; i++) {
        struct client *client = &clients[i];
        client->flow = i;
        client->peer = &peer;
        client->pcb = tcp_new_ip_type(IPADDR_TYPE_V4);
        assert(client->pcb);
        tcp_arg(client->pcb, client);
        tcp_nagle_disable(client->pcb);
        assert(tcp_connect(client->pcb, &destination, (u16_t)(test_port + i), connected) == ERR_OK);
    }
    struct pollfd ready = { .fd = fd, .events = POLLIN };
    while (peer.completed < flow_count) {
        for (unsigned i = 0; i < flow_count; i++) {
            struct client *client = &clients[i];
            if (sends_upload(i) && client->connected && !client->complete) fill_upload(client);
        }
        assert(poll(&ready, 1, 5) >= 0);
        if (peer_pause_us && (ready.revents & POLLIN)) usleep(peer_pause_us);
        for (unsigned burst = 0; burst < 64 && peer.completed < flow_count; burst++) {
            unsigned char packet[mtu];
            ssize_t n = recv(fd, packet, sizeof packet, MSG_DONTWAIT | MSG_TRUNC);
            if (n == -1 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            assert(n > 0 && n <= mtu);
            struct pbuf *p = pbuf_alloc(PBUF_RAW, n, PBUF_RAM);
            assert(p && pbuf_take(p, packet, n) == ERR_OK);
            assert(iface.input(p, &iface) == ERR_OK);
        }
        double now = seconds(CLOCK_MONOTONIC);
        if (now >= next_timer) {
            tcp_tmr();
            next_timer += 0.25;
        }
        if (now - start >= 20) {
            size_t submitted = 0, received = 0;
            for (unsigned i = 0; i < flow_count; i++) {
                submitted += clients[i].submitted;
                received += clients[i].received;
            }
            fprintf(stderr, "peer timeout: submitted=%zu received=%zu sends_backpressured=%u completed=%u/%u\n",
                    submitted, received, peer.backpressure, peer.completed, flow_count);
            _exit(2);
        }
    }
    double duration = seconds(CLOCK_MONOTONIC) - start;
    size_t total = amount * flow_count;
    printf("%s %s %zu bytes %.3f s %.2f Mbps peer_backpressure=%u flows=%u\n", backend,
           direction, total, duration, total * 8.0 / duration / 1000000,
           peer.backpressure, flow_count);
    fflush(stdout);
}

static void *run_engine(void *arg) {
    const char *backend = arg;
    assert(pthread_setname_np(pthread_self(), backend) == 0);
    double start = seconds(CLOCK_THREAD_CPUTIME_ID);
    if (strcmp(backend, "hev") == 0) {
        unsigned char config[512];
        int length = snprintf((char *)config, sizeof config,
            "tunnel:\n  name: bench\n  mtu: 1280\n  ipv4: '198.18.0.1'\n  icmp: 'off'\n"
            "socks5:\n  port: %d\n  address: '127.0.0.1'\n  udp: 'udp'\n"
            "misc:\n  log-level: error\n  task-stack-size: 262144\n  tcp-buffer-size: %u\n",
            socks_port, app_buffers ? 262144u : 65536u);
        assert(hev_socks5_tunnel_main_from_str(config, length, engine_fd) == 0);
    } else {
        assert(zeptun_run(zeptun) == ZEPTUN_OK);
    }
    printf("%s engine_cpu_seconds=%.3f\n", backend, seconds(CLOCK_THREAD_CPUTIME_ID) - start);
    return NULL;
}

int main(int argc, char *argv[]) {
    assert(argc >= 4 && argc <= 8 && (!strcmp(argv[1], "zeptun") || !strcmp(argv[1], "hev")));
    direction = argv[2];
    upload = !strcmp(direction, "upload");
    mixed = !strcmp(direction, "mixed");
    assert(upload || mixed || !strcmp(direction, "download"));
    amount = strtoul(argv[3], NULL, 10);
    if (argc >= 5) {
        char *end = NULL;
        unsigned long delay = strtoul(argv[4], &end, 10);
        assert(end != argv[4] && *end == '\0' && delay <= 20000);
        peer_pause_us = (unsigned)delay;
    }
    if (argc >= 6) {
        assert(!strcmp(argv[5], "app-buffers"));
        app_buffers = true;
    }
    if (argc >= 7) {
        unsigned long count = strtoul(argv[6], NULL, 10);
        assert(count > 0 && count <= max_flows);
        flow_count = (unsigned)count;
    }
    if (argc == 8) {
        char *end = NULL;
        unsigned long delay = strtoul(argv[7], &end, 10);
        assert(end != argv[7] && *end == '\0' && delay <= 20000);
        socks_pause_us = (unsigned)delay;
    }
    assert(amount > 0 && amount <= (256u << 20) / flow_count);
    assert(!mixed || flow_count % 2 == 0);
    unsigned state = 0x554143u;
    for (unsigned i = 0; i < flow_count; i++) {
        for (size_t j = 0; j < payload_chunk; j++) {
            state = state * 1664525u + 1013904223u;
            payload[i][j] = (unsigned char)(state >> 24);
        }
    }
    signal(SIGPIPE, SIG_IGN);
    alarm(25);
    int pair[2], ready[2];
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pair) == 0);
    if (app_buffers) {
        int socket_buffer = 256 * 1024;
        for (size_t i = 0; i < 2; i++) {
            assert(setsockopt(pair[i], SOL_SOCKET, SO_SNDBUF, &socket_buffer, sizeof socket_buffer) == 0);
            assert(setsockopt(pair[i], SOL_SOCKET, SO_RCVBUF, &socket_buffer, sizeof socket_buffer) == 0);
        }
        socklen_t length = sizeof socket_buffer;
        assert(getsockopt(pair[0], SOL_SOCKET, SO_SNDBUF, &socket_buffer, &length) == 0);
        printf("app_socket_sndbuf=%d\n", socket_buffer);
        fflush(stdout);
    } else if (peer_pause_us) {
        int send_buffer = 16 * 1024;
        assert(setsockopt(pair[0], SOL_SOCKET, SO_SNDBUF, &send_buffer, sizeof send_buffer) == 0);
    }
    assert(pipe(ready) == 0);
    engine_fd = pair[0];
    pid_t peer = fork();
    assert(peer >= 0);
    if (peer == 0) {
        close(engine_fd);
        close(ready[1]);
        char signal;
        assert(read(ready[0], &signal, 1) == 1);
        close(ready[0]);
        benchmark_peer(pair[1], argv[1]);
        _exit(0);
    }

    // Keep the peer FD open until the backend stops so HEV's TUN loop never sees EOF.
    close(ready[0]);
    socks_fd = socket(AF_INET, SOCK_STREAM, 0);
    assert(socks_fd >= 0);
    struct sockaddr_in loopback = { .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    assert(bind(socks_fd, (struct sockaddr *)&loopback, sizeof loopback) == 0);
    assert(listen(socks_fd, (int)flow_count) == 0);
    socklen_t length = sizeof loopback;
    assert(getsockname(socks_fd, (struct sockaddr *)&loopback, &length) == 0);
    socks_port = ntohs(loopback.sin_port);
    if (!strcmp(argv[1], "zeptun")) {
        char config[384];
        int count = snprintf(config, sizeof config,
            "{\"preset\":\"mobile\",\"tun\":{\"fd\":%d,\"mtu\":1280,\"configure\":false},"
            "\"stack\":{\"mode\":\"userspace\",\"icmp\":\"drop\"},"
            "\"io\":{\"backend\":\"epoll\",\"workers\":1,\"elastic\":\"off\"},"
            "\"handler\":{\"kind\":\"socks5\",\"socks5\":{\"server\":\"127.0.0.1:%d\",\"udp\":false,\"pipeline\":false,\"pool_size\":0}}}",
            engine_fd, socks_port);
        assert(zeptun_create_from_json(config, count, &zeptun) == ZEPTUN_OK);
    }
    pthread_t engine, server;
    assert(pthread_create(&server, NULL, socks_server, NULL) == 0);
    assert(pthread_create(&engine, NULL, run_engine, argv[1]) == 0);
    if (zeptun) {
        for (int i = 0; i < 100 && !zeptun_is_ready(zeptun); i++) usleep(10000);
        assert(zeptun_is_ready(zeptun));
    } else {
        usleep(150000);
    }
    assert(write(ready[1], "x", 1) == 1);
    close(ready[1]);
    int status;
    assert(waitpid(peer, &status, 0) == peer);
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) return 1;
    assert(pthread_join(server, NULL) == 0);
    if (zeptun) {
        assert(zeptun_stop(zeptun) == ZEPTUN_OK);
    } else {
        hev_socks5_tunnel_quit();
    }
    assert(pthread_join(engine, NULL) == 0);
    if (zeptun) {
        ZeptunStats stats;
        assert(zeptun_stats(zeptun, &stats) == ZEPTUN_OK);
        printf("tunnel_rx_dropped=%llu tunnel_tx_dropped=%llu pool_exhausted=%llu tcp_retransmits=%llu\n",
               (unsigned long long)stats.rx_dropped, (unsigned long long)stats.tx_dropped,
               (unsigned long long)stats.pool_exhausted, (unsigned long long)stats.tcp_retransmits);
        zeptun_destroy(zeptun);
    }
    close(socks_fd);
    close(pair[1]);
    close(engine_fd);
    return 0;
}
