#define _GNU_SOURCE
#include <arpa/inet.h>
#include <assert.h>
#include <errno.h>
#include <netinet/in.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include "hev-socks5-tunnel.h"
#include "zeptun.h"

extern bool zeptun_is_ready(Zeptun *);

enum { payload_size = 1200, ip_udp_header = 28, socks_header = 10, max_packets = 60000 };
static const unsigned char socks_target[socks_header] = {0,0,0,1,198,18,0,2,0x23,0x28};
static int tunnel[2], tcp_socket, udp_socket, control_socket;
static struct sockaddr_in relay_peer;
static unsigned packet_count, packets_per_second;
static bool upload;
static atomic_bool producer_done;
static uint16_t tcp_port, udp_port;
static Zeptun *zeptun;
static unsigned char expected[payload_size];
static uint64_t delays[max_packets];
static bool seen[max_packets];

static uint64_t ns(clockid_t clock) {
    struct timespec time;
    assert(clock_gettime(clock, &time) == 0);
    return (uint64_t)time.tv_sec * 1000000000 + time.tv_nsec;
}

static void write16(unsigned char *p, unsigned n) {
    p[0] = n >> 8;
    p[1] = n;
}

static void tune_socket(int fd) {
    int size = 256 * 1024;
    assert(setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &size, sizeof size) == 0);
    assert(setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &size, sizeof size) == 0);
    const struct timeval timeout = {.tv_usec = 250000};
    assert(setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout) == 0);
}

static int local_socket(int type, uint16_t *port) {
    int fd = socket(AF_INET, type, 0);
    assert(fd >= 0);
    struct sockaddr_in address = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    assert(bind(fd, (struct sockaddr *)&address, sizeof address) == 0);
    socklen_t length = sizeof address;
    assert(getsockname(fd, (struct sockaddr *)&address, &length) == 0);
    *port = ntohs(address.sin_port);
    return fd;
}

static void *associate(void *unused) {
    (void)unused;
    control_socket = accept(tcp_socket, NULL, NULL);
    assert(control_socket >= 0);
    unsigned char message[256];
    assert(recv(control_socket, message, 2, MSG_WAITALL) == 2 && message[0] == 5 && message[1] > 0);
    unsigned len = message[1];
    assert(recv(control_socket, message, len, MSG_WAITALL) == len && memchr(message, 0, len));
    unsigned char greeting[] = {5,0};
    assert(write(control_socket, greeting, sizeof greeting) == sizeof greeting);
    assert(recv(control_socket, message, 4, MSG_WAITALL) == 4 && message[0] == 5 && message[1] == 3);
    assert(message[3] == 1 || message[3] == 4);
    len = message[3] == 1 ? 6 : 18;
    assert(recv(control_socket, message, len, MSG_WAITALL) == len);
    unsigned char reply[] = {5,0,0,1,127,0,0,1,0,0};
    write16(reply + 8, udp_port);
    assert(write(control_socket, reply, sizeof reply) == sizeof reply);
    return NULL;
}

static void *run_engine(void *opaque) {
    const char *name = opaque;
    uint64_t start = ns(CLOCK_THREAD_CPUTIME_ID);
    if (zeptun) {
        assert(zeptun_run(zeptun) == ZEPTUN_OK);
    } else {
        char config[384];
        int len = snprintf(config, sizeof config,
            "tunnel:\n  name: bench\n  mtu: 1280\n  ipv4: '198.18.0.1'\n  icmp: 'off'\n"
            "socks5:\n  port: %u\n  address: '127.0.0.1'\n  udp: 'udp'\n"
            "misc:\n  log-level: error\n  task-stack-size: 262144\n", tcp_port);
        assert(len > 0 && (size_t)len < sizeof config);
        assert(hev_socks5_tunnel_main_from_str((unsigned char *)config, len, tunnel[0]) == 0);
    }
    printf("%s engine_cpu=%.4f\n", name, (ns(CLOCK_THREAD_CPUTIME_ID) - start) / 1e9);
    return NULL;
}

static void send_tun(const unsigned char *payload) {
    unsigned char packet[ip_udp_header + payload_size] = {
        0x45,0,0,0,0,0,0x40,0,64,17,0,0,198,18,0,1,198,18,0,2,0xc3,0x50,0x23,0x28,0,0,0,0
    };
    write16(packet + 2, sizeof packet);
    write16(packet + 24, payload_size + 8);
    unsigned checksum = 0;
    for (size_t i = 0; i < 20; i += 2) checksum += (packet[i] << 8) | packet[i + 1];
    while (checksum >> 16) checksum = (checksum & 0xffff) + (checksum >> 16);
    write16(packet + 10, ~checksum);
    memcpy(packet + ip_udp_header, payload, payload_size);
    assert(write(tunnel[1], packet, sizeof packet) == sizeof packet);
}

static void send_relay(const unsigned char *payload) {
    unsigned char message[socks_header + payload_size];
    memcpy(message, socks_target, socks_header);
    memcpy(message + socks_header, payload, payload_size);
    assert(sendto(udp_socket, message, sizeof message, 0,
                  (struct sockaddr *)&relay_peer, sizeof relay_peer) == sizeof message);
}

static void *produce(void *unused) {
    (void)unused;
    unsigned char payload[payload_size];
    memcpy(payload, expected, sizeof payload);
    uint64_t start = ns(CLOCK_MONOTONIC);
    for (unsigned i = 0; i < packet_count; i++) {
        if (i % 8 == 0) {
            uint64_t at = start + (uint64_t)i * 1000000000 / packets_per_second;
            struct timespec sleep_until = {.tv_sec = at / 1000000000, .tv_nsec = at % 1000000000};
            int result;
            do { result = clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &sleep_until, NULL); } while (result == EINTR);
            assert(result == 0);
        }
        uint64_t sent = ns(CLOCK_MONOTONIC);
        memcpy(payload, &i, sizeof i);
        memcpy(payload + sizeof i, &sent, sizeof sent);
        if (upload) send_tun(payload); else send_relay(payload);
    }
    atomic_store(&producer_done, true);
    return NULL;
}

static int compare_delay(const void *a, const void *b) {
    uint64_t x = *(const uint64_t *)a, y = *(const uint64_t *)b;
    return (x > y) - (x < y);
}

int main(int argc, char **argv) {
    assert(argc == 5 && (!strcmp(argv[1], "hev") || !strcmp(argv[1], "zeptun")));
    upload = !strcmp(argv[2], "up");
    assert(upload || !strcmp(argv[2], "down"));
    packet_count = strtoul(argv[3], NULL, 10);
    packets_per_second = strtoul(argv[4], NULL, 10);
    assert(packet_count > 0 && packet_count <= max_packets && packets_per_second >= 1000);
    memset(expected, 0x6e, sizeof expected);
    signal(SIGPIPE, SIG_IGN);
    alarm(24);
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, tunnel) == 0);
    tune_socket(tunnel[0]);
    tune_socket(tunnel[1]);
    tcp_socket = local_socket(SOCK_STREAM, &tcp_port);
    udp_socket = local_socket(SOCK_DGRAM, &udp_port);
    tune_socket(udp_socket);
    assert(listen(tcp_socket, 1) == 0);
    if (!strcmp(argv[1], "zeptun")) {
        char config[512];
        int len = snprintf(config, sizeof config,
            "{\"preset\":\"mobile\",\"tun\":{\"fd\":%d,\"mtu\":1280,\"configure\":false},"
            "\"stack\":{\"mode\":\"userspace\",\"icmp\":\"drop\"},"
            "\"io\":{\"backend\":\"epoll\",\"workers\":1,\"elastic\":\"off\"},"
            "\"handler\":{\"kind\":\"socks5\",\"socks5\":{\"server\":\"127.0.0.1:%u\",\"udp\":true,\"pipeline\":false,\"pool_size\":0}}}",
            tunnel[0], tcp_port);
        assert(len > 0 && (size_t)len < sizeof config);
        assert(zeptun_create_from_json(config, len, &zeptun) == ZEPTUN_OK);
    }
    pthread_t server, engine;
    assert(pthread_create(&server, NULL, associate, NULL) == 0);
    assert(pthread_create(&engine, NULL, run_engine, argv[1]) == 0);
    if (zeptun) {
        for (int i = 0; i < 100 && !zeptun_is_ready(zeptun); i++) usleep(10000);
        assert(zeptun_is_ready(zeptun));
    } else usleep(150000);

    unsigned char packet[2048];
    ssize_t n = -1;
    for (unsigned i = 0; i < 6 && n < 0; i++) {
        send_tun(expected);
        socklen_t len = sizeof relay_peer;
        n = recvfrom(udp_socket, packet, sizeof packet, 0, (struct sockaddr *)&relay_peer, &len);
    }
    assert(n == socks_header + payload_size && memcmp(packet, socks_target, socks_header) == 0);
    assert(pthread_join(server, NULL) == 0);

    unsigned got = 0, duplicates = 0, reordered = 0, top = 0;
    uint64_t start = ns(CLOCK_MONOTONIC), last_received = start;
    pthread_t producer;
    assert(pthread_create(&producer, NULL, produce, NULL) == 0);
    int input = upload ? udp_socket : tunnel[1];
    unsigned offset = upload ? socks_header : ip_udp_header;
    while (got < packet_count) {
        n = recv(input, packet, sizeof packet, MSG_TRUNC);
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            if (atomic_load(&producer_done)) break;
            continue;
        }
        if (!upload && n >= 20 && (packet[0] >> 4 != 4 || packet[9] != 17)) continue;
        if (n != offset + payload_size) {
            fprintf(stderr, "unexpected packet length=%zd expected=%u ip=%02x proto=%u\n",
                    n, offset + payload_size, packet[0], packet[9]);
        }
        assert(n == offset + payload_size);
        if (upload) assert(memcmp(packet, socks_target, socks_header) == 0);
        else assert(packet[0] == 0x45 && packet[9] == 17 && packet[12] == 198 && packet[16] == 198 &&
                    packet[15] == 2 && packet[19] == 1 && packet[20] == 0x23 && packet[21] == 0x28 &&
                    packet[22] == 0xc3 && packet[23] == 0x50);
        const unsigned char *body = packet + offset;
        if (memcmp(body, expected, payload_size) == 0) continue;  // Late association warm-up.
        unsigned seq;
        uint64_t sent;
        memcpy(&seq, body, sizeof seq);
        memcpy(&sent, body + sizeof seq, sizeof sent);
        assert(seq < packet_count && memcmp(body + sizeof seq + sizeof sent,
               expected + sizeof seq + sizeof sent, payload_size - sizeof seq - sizeof sent) == 0);
        if (seen[seq]) { duplicates++; continue; }
        seen[seq] = true;
        if (seq < top) reordered++;
        else top = seq;
        last_received = ns(CLOCK_MONOTONIC);
        delays[got++] = last_received - sent;
    }
    assert(pthread_join(producer, NULL) == 0);
    double elapsed = (last_received - start) / 1e9;
    qsort(delays, got, sizeof delays[0], compare_delay);
    double p95 = got ? delays[(got - 1) * 95 / 100] / 1e6 : 0;
    printf("%s %s pps=%u sent=%u received=%u loss=%u duplicate=%u reordered=%u p95_ms=%.3f mbps=%.2f\n",
           argv[1], argv[2], packets_per_second, packet_count, got, packet_count - got,
           duplicates, reordered, p95, elapsed > 0 ? (double)got * payload_size * 8 / elapsed / 1e6 : 0);
    if (zeptun) assert(zeptun_stop(zeptun) == ZEPTUN_OK);
    else hev_socks5_tunnel_quit();
    assert(pthread_join(engine, NULL) == 0);
    if (zeptun) {
        ZeptunStats stats;
        assert(zeptun_stats(zeptun, &stats) == ZEPTUN_OK);
        printf("tx_dropped=%llu rx_dropped=%llu pool_exhausted=%llu\n",
               (unsigned long long)stats.tx_dropped, (unsigned long long)stats.rx_dropped,
               (unsigned long long)stats.pool_exhausted);
        zeptun_destroy(zeptun);
    }
    close(control_socket);
    close(tcp_socket);
    close(udp_socket);
    close(tunnel[0]);
    close(tunnel[1]);
    return 0;
}
