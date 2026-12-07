#include <assert.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include "zeptun.h"

extern bool zeptun_is_ready(Zeptun *);

static const struct timespec millisecond = { .tv_nsec = 1000000 };

static void *run(void *arg) {
    assert(zeptun_run(arg) == ZEPTUN_OK);
    return NULL;
}

static unsigned char query[] = {
    0x45,0,0,57,0,0,0x40,0,64,17,0,0, 198,18,0,1,198,18,0,2,
    0xd5,0x67,0,53,0,37,0,0, 0x12,0x34,1,0,0,1,0,0,0,0,0,0,
    7,'e','x','a','m','p','l','e',3,'c','o','m',0,0,1,0,1
};

static ZeptunStats await_dns_answers(Zeptun *tun, uint64_t expected) {
    ZeptunStats stats;
    for (int i = 0; i < 1000; i++) {
        assert(zeptun_stats(tun, &stats) == ZEPTUN_OK);
        if (stats.dns_fake_answers == expected) return stats;
        nanosleep(&millisecond, NULL);
    }
    fprintf(stderr, "DNS burst incomplete: %llu of %llu\n",
            (unsigned long long)stats.dns_fake_answers, (unsigned long long)expected);
    assert(stats.dns_fake_answers == expected);
    return stats;
}

static void send_dns_burst(int fd, unsigned count) {
    for (unsigned i = 0; i < count; i++) {
        query[29] = (unsigned char)i;
        assert(write(fd, query, sizeof query) == sizeof query);
    }
}

static void check_packet_backpressure(Zeptun *tun, const int fd[2]) {
    int send_buffer = 4096;
    assert(setsockopt(fd[0], SOL_SOCKET, SO_SNDBUF, &send_buffer, sizeof send_buffer) == 0);
    send_dns_burst(fd[1], 32);
    ZeptunStats stats = await_dns_answers(tun, 25 + 32);
    assert(stats.tx_packets < 25 + 32 && stats.tx_dropped == 0);
    for (unsigned i = 0; i < 32; i++) {
        unsigned char reply[256];
        ssize_t length = read(fd[1], reply, sizeof reply);
        assert(length >= 73 && reply[28] == 0x12 && reply[29] == i);
    }
    const uint64_t total = 25 + 32 + 192;
    send_dns_burst(fd[1], 192);
    stats = await_dns_answers(tun, total);
    // The fresh burst fills the 128-slot queue. Stop while accepted writes are still pending.
    assert(stats.tx_dropped > 0);
    assert(stats.tx_packets + stats.tx_dropped < total);
    assert(total - stats.tx_packets - stats.tx_dropped <= 128);
    query[29] = 0x34;
}

int main(void) {
    unsigned sum = 0;
    for (int i = 0; i < 20; i += 2) sum += (query[i] << 8) | query[i+1];
    while (sum >> 16) sum = (sum & 0xffff) + (sum >> 16);
    query[10] = (~sum >> 8) & 0xff;
    query[11] = ~sum & 0xff;
    for (int iteration = 0; iteration < 20; ++iteration) {
        int fd[2];
        assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, fd) == 0);
        struct timeval timeout = { .tv_sec = 2 };
        assert(setsockopt(fd[1], SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout) == 0);
        char cfg[512];
        int len = snprintf(cfg, sizeof cfg,
            "{\"preset\":\"mobile\",\"tun\":{\"fd\":%d,\"mtu\":1280,\"configure\":false},"
            "\"stack\":{\"mode\":\"userspace\",\"icmp\":\"drop\"},"
            "\"io\":{\"backend\":\"epoll\",\"workers\":1,\"elastic\":\"off\"},"
            "\"handler\":{\"kind\":\"socks5\",\"socks5\":"
            "{\"server\":\"127.0.0.1:9050\",\"udp\":false,\"pipeline\":false}},"
            "\"dns\":{\"fake_ip\":true,\"fake_ranges\":[\"100.64.0.0/10\"],"
            "\"address\":[\"198.18.0.2\"],\"cache_size\":10000,\"ttl\":1}}", fd[0]);
        Zeptun *tun = NULL;
        int rc = zeptun_create_from_json(cfg, len, &tun);
        if (rc != ZEPTUN_OK) fprintf(stderr, "create: %d (%s)\n", rc, zeptun_strerror(rc));
        assert(rc == ZEPTUN_OK);
        pthread_t thread;
        assert(pthread_create(&thread, NULL, run, tun) == 0);
        for (int i = 0; !zeptun_is_ready(tun) && i < 1000; ++i) nanosleep(&millisecond, NULL);
        assert(zeptun_is_ready(tun));
        assert(zeptun_run(tun) == ZEPTUN_ERR_ALREADY_RUNNING);
        for (int i = 0; i < 25; ++i) {
            assert(write(fd[1], query, sizeof query) == sizeof query);
            unsigned char reply[256];
            int n = read(fd[1], reply, sizeof reply);
            assert(n >= 73 && reply[28] == 0x12 && reply[29] == 0x34);
            assert(reply[n-4] == 100 && (reply[n-3] & 0xc0) == 0x40);
        }
        ZeptunStats stats;
        for (int i = 0; i < 250; i++) {
            assert(zeptun_stats(tun, &stats) == ZEPTUN_OK);
            if (stats.rx_packets >= 25 && stats.tx_packets >= 25 && stats.dns_fake_answers >= 25) break;
            nanosleep(&millisecond, NULL);
        }
        if (stats.rx_packets != 25 || stats.tx_packets != 25 || stats.dns_fake_answers != 25)
            fprintf(stderr, "rx=%llu tx=%llu fake=%llu\n", (unsigned long long)stats.rx_packets,
                (unsigned long long)stats.tx_packets, (unsigned long long)stats.dns_fake_answers);
        assert(stats.rx_packets == 25 && stats.tx_packets == 25 && stats.dns_fake_answers == 25);
        if (iteration == 0) check_packet_backpressure(tun, fd);
        assert(zeptun_stop(tun) == ZEPTUN_OK);
        assert(pthread_join(thread, NULL) == 0);
        zeptun_destroy(tun);
        assert(fcntl(fd[0], F_GETFD) >= 0);
        close(fd[0]);
        close(fd[1]);
    }
    puts("500 DNS round trips, ordered packet retries, stop with pending writes, duplicate run and borrowed FD verified");
    return 0;
}
