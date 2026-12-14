/* SPDX-License-Identifier: Apache-2.0 */
#define _GNU_SOURCE
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <glob.h>
#include <inttypes.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#ifndef SYSFS_ROOT
#define SYSFS_ROOT "/sys"
#endif
#ifndef PROC_MOUNTS
#define PROC_MOUNTS "/proc/mounts"
#endif
#define POWER_MONITOR SYSFS_ROOT "/class/powercap/qpt"
#define CPU_POLICIES SYSFS_ROOT "/devices/system/cpu/cpufreq/policy[0-9]*"
#define GPU_CLOCK SYSFS_ROOT "/class/kgsl/kgsl-3d0/gpuclk"
#define THERMAL_ZONES SYSFS_ROOT "/class/thermal/thermal_zone[0-9]*"
#define SOC_MACHINE SYSFS_ROOT "/devices/soc0/machine"
#define SYSFS_CPU_ONLINE SYSFS_ROOT "/devices/system/cpu/online"
#define SYSFS_CPU_DIR SYSFS_ROOT "/devices/system/cpu"
#ifndef PROC_STAT
#define PROC_STAT "/proc/stat"
#endif
#define MAX_CPU_CORES 8
#define ALL_CORES ((1U << MAX_CPU_CORES) - 1)
#define SM8850_MID_CORES 0x3fU
#define SM8850_LARGE_CORES 0xc0U
#define MAX_THERMAL_ZONES 16
#define SECOND_NS UINT64_C(1000000000)
#define LEASE_NS (15 * SECOND_NS)
#define PMH0110_REVID_TYPE 0x51U
#define PMH0110_REVID_SUBTYPE 0x61U
#define PMH0110_SMPS_CTRL_TYPE 0x1cU
#define PMH0110_SMPS_CTRL_SUBTYPE 0x19U
#define PMIC_MIN_VALID_MV 300U
#define PMIC_MAX_VALID_MV 1500U

struct cpu_core_jiffies {
    uint64_t busy;
    uint64_t total;
    bool valid;
};

struct rail {
    const char *directory;
    char name[64];
};

struct pmic_dev {
    const char *regmap_id;
    char addr_path[PATH_MAX];
    char count_path[PATH_MAX];
    char data_path[PATH_MAX];
    bool ready;
};

struct pmic_rail {
    const char *key;
    size_t dev_index;
    uint16_t base_addr;
    bool ready;
};

struct pmic_reading {
    bool ok;
    uint16_t valid_mv;
    uint16_t set_mv;
};

enum pmic_dev_idx {
    PMIC_05 = 0,
    PMIC_06 = 1,
    PMIC_08 = 2,
    PMIC_DEV_COUNT = 3,
};

enum pmic_rail_idx {
    RAIL_APC0 = 0,
    RAIL_APC1 = 1,
    RAIL_AMX0 = 2,
    RAIL_AMX1 = 3,
    RAIL_GFX = 4,
    RAIL_CX = 5,
    RAIL_MX = 6,
    PMIC_RAIL_COUNT = 7,
};

struct pmic_context {
    struct pmic_dev devs[PMIC_DEV_COUNT];
    struct pmic_rail rails[PMIC_RAIL_COUNT];
    bool any_ready;
};

struct lease {
    const char *path;
    struct timespec modified;
    uint64_t refreshed_ns;
};

static volatile sig_atomic_t stopping;

static void stop_monitor(int signum) {
    (void)signum;
    stopping = 1;
}

static uint64_t sample_time(void) {
    struct timespec now;
    clock_gettime(CLOCK_BOOTTIME, &now);
    return (uint64_t)now.tv_sec * SECOND_NS + (uint64_t)now.tv_nsec;
}

static bool read_text(const char *path, char *text, size_t size) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t length = read(fd, text, size - 1);
    int error = errno;
    close(fd);
    if (length <= 0) {
        errno = length < 0 ? error : EIO;
        return false;
    }
    while (length > 0 && isspace((unsigned char)text[length - 1])) --length;
    text[length] = '\0';
    return true;
}

static bool read_number(const char *path, uint64_t *value) {
    char text[32];
    if (!read_text(path, text, sizeof(text))) return false;
    char *end;
    errno = 0;
    unsigned long long parsed = strtoull(text, &end, 10);
    if (!isdigit((unsigned char)text[0]) || *end || errno) {
        errno = EINVAL;
        return false;
    }
    *value = parsed;
    return true;
}

static bool read_attribute(const char *directory, const char *name, uint64_t *value) {
    char path[PATH_MAX];
    int length = snprintf(path, sizeof(path), "%s/%s", directory, name);
    return length > 0 && (size_t)length < sizeof(path) && read_number(path, value);
}

static bool set_enabled(const char *text) {
    int fd = open(POWER_MONITOR "/enabled", O_WRONLY | O_CLOEXEC);
    if (fd < 0) return false;
    bool written = write(fd, text, 2) == 2;
    close(fd);
    return written;
}

static bool lease_is_live(struct lease *lease) {
    if (!lease->path) return true;
    struct stat info;
    if (stat(lease->path, &info) != 0 || !S_ISREG(info.st_mode)) return false;
    uint64_t now = sample_time();
    if (!lease->refreshed_ns || lease->modified.tv_sec != info.st_mtim.tv_sec ||
        lease->modified.tv_nsec != info.st_mtim.tv_nsec) {
        lease->refreshed_ns = now;
        lease->modified = info.st_mtim;
    }
    return now - lease->refreshed_ns < LEASE_NS;
}

static bool wait_until(uint64_t deadline, bool watch_stdin) {
    uint64_t now = sample_time();
    int timeout_ms = deadline > now ? (int)((deadline - now + 999999) / 1000000) : 0;
    struct pollfd input = { .fd = STDIN_FILENO, .events = POLLIN };
    return !stopping && poll(&input, watch_stdin ? 1 : 0, timeout_ms) == 0 && !stopping;
}

static size_t load_rails(const glob_t *zones, struct rail *rails) {
    size_t count = 0;
    for (size_t i = 0; i < zones->gl_pathc; ++i) {
        char path[PATH_MAX];
        struct rail *rail = &rails[count];
        rail->directory = zones->gl_pathv[i];
        int length = snprintf(path, sizeof(path), "%s/name", rail->directory);
        if (length < 0 || (size_t)length >= sizeof(path) ||
            !read_text(path, rail->name, sizeof(rail->name))) continue;
        const char *end = rail->name + strspn(rail->name,
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.");
        if (!rail->name[0] || *end || strncmp(rail->name, "debug-", 6) == 0) continue;
        ++count;
    }
    return count;
}

static unsigned long parse_policy_num(const char *policy_path) {
    const char *base = strrchr(policy_path, '/');
    const char *p = base ? base + 1 : policy_path;
    if (strncmp(p, "policy", 6) != 0 || !isdigit((unsigned char)p[6])) return ULONG_MAX;
    return strtoul(p + 6, NULL, 10);
}

static bool starts_with_ci(const char *str, const char *prefix) {
    while (*prefix) {
        if (!*str || tolower((unsigned char)*str) != tolower((unsigned char)*prefix)) return false;
        ++str;
        ++prefix;
    }
    return true;
}

static bool is_sm8850_machine(void) {
    char machine[64];
    if (!read_text(SOC_MACHINE, machine, sizeof(machine))) return false;
    return starts_with_ci(machine, "canoe") || starts_with_ci(machine, "kaanapali") ||
           starts_with_ci(machine, "sm8850");
}

/* Kernel cpulists can use ranges (online) or space-separated IDs (related_cpus).
 * Never use a partial parse to turn a missing bit into an explicit offline state. */
static bool parse_cpu_list(const char *p, uint32_t *mask) {
    uint32_t parsed = 0;
    while (isspace((unsigned char)*p)) ++p;
    while (*p) {
        if (!isdigit((unsigned char)*p)) return false;
        char *end;
        unsigned long start = strtoul(p, &end, 10);
        unsigned long stop = start;
        if (*end == '-') {
            p = end + 1;
            if (!isdigit((unsigned char)*p)) return false;
            stop = strtoul(p, &end, 10);
        }
        if (stop < start || stop >= MAX_CPU_CORES) return false;
        for (unsigned long c = start; c <= stop; ++c) parsed |= 1U << c;
        p = end;
        while (isspace((unsigned char)*p)) ++p;
        if (*p == ',') {
            ++p;
            while (isspace((unsigned char)*p)) ++p;
            if (!*p) return false;
        } else if (*p && p == end) return false;
    }
    if (!parsed) return false;
    *mask = parsed;
    return true;
}

static int policy_cluster(const char *path, unsigned long number) {
    const char *attrs[] = { "related_cpus", "affected_cpus" };
    for (size_t i = 0; i < sizeof(attrs) / sizeof(attrs[0]); ++i) {
        char attr[PATH_MAX], text[128];
        int len = snprintf(attr, sizeof(attr), "%s/%s", path, attrs[i]);
        if (len <= 0 || (size_t)len >= sizeof(attr) || !read_text(attr, text, sizeof(text)) || !*text)
            continue;
        uint32_t mask;
        if (!parse_cpu_list(text, &mask)) return -1;
        if (!(mask & ~SM8850_MID_CORES)) return 0;
        if (!(mask & ~SM8850_LARGE_CORES)) return 1;
        return -1;
    }
    /* Offline clusters can reject attribute reads. Only trust known policy IDs. */
    return number == 0 ? 0 : number == 6 ? 1 : -1;
}

static void pick_cpu_policies(const glob_t *policies, const char **mid, const char **large) {
    struct {
        const char *path;
        unsigned long num;
        uint64_t max;
    } items[8];
    size_t n = 0;

    for (size_t i = 0; i < policies->gl_pathc && n < 8; ++i) {
        const char *policy = policies->gl_pathv[i];
        char cur_path[PATH_MAX];
        int len = snprintf(cur_path, sizeof(cur_path), "%s/scaling_cur_freq", policy);
        if (len <= 0 || (size_t)len >= sizeof(cur_path) || access(cur_path, R_OK) != 0) continue;
        uint64_t max = 0;
        if (!read_attribute(policy, "cpuinfo_max_freq", &max) || !max) {
            if (!read_attribute(policy, "scaling_max_freq", &max)) max = 0;
        }
        items[n].path = policy;
        items[n].num = parse_policy_num(policy);
        items[n].max = max;
        ++n;
    }

    if (n == 0) return;

    /* SM8850 has CPU0-5 on APC0 and CPU6-7 on APC1. Never sort these by
     * transient frequency caps, or infer an unreadable peer's identity by order. */
    uint64_t soc_id;
    if (n == 1 || is_sm8850_machine() ||
        (read_number(SYSFS_ROOT "/devices/soc0/soc_id", &soc_id) && soc_id == 660)) {
        const char *matched[2] = { NULL, NULL };
        unsigned int counts[2] = {0};
        for (size_t i = 0; i < n; ++i) {
            int cluster = policy_cluster(items[i].path, items[i].num);
            if (cluster < 0) continue;
            matched[cluster] = items[i].path;
            ++counts[cluster];
        }
        *mid = counts[0] == 1 ? matched[0] : NULL;
        *large = counts[1] == 1 ? matched[1] : NULL;
        return;
    }

    /* Sort ascending by policy number (policy0 < policy6 ...). */
    for (size_t i = 0; i < n; ++i) {
        for (size_t j = i + 1; j < n; ++j) {
            if (items[j].num < items[i].num) {
                typeof(items[0]) tmp = items[i];
                items[i] = items[j];
                items[j] = tmp;
            }
        }
    }

    /* If every policy reported a max frequency, pick the two highest-max policies. */
    bool all_have_max = true;
    for (size_t i = 0; i < n; ++i) {
        if (items[i].max == 0) {
            all_have_max = false;
            break;
        }
    }
    if (all_have_max) {
        uint64_t mid_max = 0, large_max = 0;
        for (size_t i = 0; i < n; ++i) {
            if (items[i].max > large_max) {
                *mid = *large;
                mid_max = large_max;
                *large = items[i].path;
                large_max = items[i].max;
            } else if (items[i].max > mid_max) {
                *mid = items[i].path;
                mid_max = items[i].max;
            }
        }
        return;
    }

    /*
     * When a hotplugged/power-collapsed cluster (e.g. policy6 on SM8850) returns EBUSY
     * on all sysfs reads at startup, fall back to the two highest-numbered policies in
     * ascending order (policy0 = mid, policy6 = large) so mid never gets misassigned to large.
     */
    *mid = items[n - 2].path;
    *large = items[n - 1].path;
}

static bool write_text(const char *path, const char *text) {
    int fd = open(path, O_WRONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    size_t len = strlen(text);
    bool ok = write(fd, text, len) == (ssize_t)len;
    close(fd);
    return ok;
}

/* Read `nbytes` (1..8) from qti-regmap-debugfs `data` (strictly O_RDONLY). */
static bool pmic_regmap_read_bytes(const struct pmic_dev *dev, uint16_t addr,
                                   uint8_t *out, size_t nbytes) {
    if (!dev->ready || nbytes == 0 || nbytes > 8) return false;
    char buf[256];
    snprintf(buf, sizeof(buf), "0x%04x\n", (unsigned int)addr);
    if (!write_text(dev->addr_path, buf)) return false;
    snprintf(buf, sizeof(buf), "%zu\n", nbytes);
    if (!write_text(dev->count_path, buf)) return false;

    int fd = open(dev->data_path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';

    size_t got = 0;
    const char *p = buf;
    while (*p && got < nbytes) {
        while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') ++p;
        if (!*p) break;
        const char *colon = strchr(p, ':');
        if (!colon) return false;
        const char *vp = colon + 1;
        while (*vp == ' ' || *vp == '\t') ++vp;
        if (!isxdigit((unsigned char)vp[0]) || !isxdigit((unsigned char)vp[1])) return false;
        char *end = NULL;
        unsigned long val = strtoul(vp, &end, 16);
        if (end == vp || val > 0xffUL) return false;
        out[got++] = (uint8_t)val;
        p = strchr(vp, '\n');
        if (!p) break;
    }
    return got == nbytes;
}

static bool pmic_should_probe(void) {
    const char *env = getenv("VOLTSET_PMIC_VOLT");
    if (env) {
        if (strcmp(env, "0") == 0) return false;
        if (strcmp(env, "1") == 0) return true;
    }
    return is_sm8850_machine();
}

static bool debugfs_has_pmic_regmaps(const char *root) {
    char p6[PATH_MAX], p8[PATH_MAX];
    int l6 = snprintf(p6, sizeof(p6), "%s/regmap/0-06/data", root);
    int l8 = snprintf(p8, sizeof(p8), "%s/regmap/0-08/data", root);
    return l6 > 0 && (size_t)l6 < sizeof(p6) && l8 > 0 && (size_t)l8 < sizeof(p8) &&
           access(p6, R_OK) == 0 && access(p8, R_OK) == 0;
}

static bool find_debugfs_root(char *out, size_t size) {
    FILE *fp = fopen(PROC_MOUNTS, "r");
    if (fp) {
        char line[PATH_MAX + 256];
        while (fgets(line, sizeof(line), fp)) {
            char dev[256], mp[PATH_MAX], fstype[64];
            if (sscanf(line, "%255s %4095s %63s", dev, mp, fstype) == 3 &&
                strcmp(fstype, "debugfs") == 0 &&
                debugfs_has_pmic_regmaps(mp)) {
                fclose(fp);
                int len = snprintf(out, size, "%s", mp);
                return len > 0 && (size_t)len < size;
            }
        }
        fclose(fp);
    }
    if (debugfs_has_pmic_regmaps("/sys/kernel/debug")) {
        int len = snprintf(out, size, "%s", "/sys/kernel/debug");
        return len > 0 && (size_t)len < size;
    }
    return false;
}

static bool pmic_read_rail_mv(const struct pmic_context *ctx, size_t idx,
                              struct pmic_reading *out) {
    out->ok = false;
    out->valid_mv = 0;
    out->set_mv = 0;
    if (idx >= PMIC_RAIL_COUNT) return false;
    const struct pmic_rail *rail = &ctx->rails[idx];
    if (!rail->ready) return false;
    uint8_t raw[4];
    if (!pmic_regmap_read_bytes(&ctx->devs[rail->dev_index],
                                (uint16_t)(rail->base_addr + 0x40U), raw, 4)) {
        return false;
    }
    uint16_t set_mv = (uint16_t)raw[0] | ((uint16_t)raw[1] << 8);
    uint16_t valid_mv = (uint16_t)raw[2] | ((uint16_t)raw[3] << 8);
    if (set_mv < PMIC_MIN_VALID_MV || set_mv > PMIC_MAX_VALID_MV) return false;
    if (valid_mv != 0 && (valid_mv < PMIC_MIN_VALID_MV || valid_mv > PMIC_MAX_VALID_MV)) {
        return false;
    }
    out->ok = true;
    out->set_mv = set_mv;
    out->valid_mv = valid_mv;
    return true;
}

static void pmic_init(struct pmic_context *ctx) {
    memset(ctx, 0, sizeof(*ctx));
    static const char *const dev_ids[PMIC_DEV_COUNT] = { "0-05", "0-06", "0-08" };
    static const struct {
        const char *key;
        size_t dev_index;
        uint16_t base_addr;
    } rail_defs[PMIC_RAIL_COUNT] = {
        { "VOLT_APC0_MV", PMIC_06, 0xb600U }, /* CPU 0-5 core (vrm.apc0 = PMH0110_G S10) */
        { "VOLT_APC1_MV", PMIC_08, 0x9e00U }, /* CPU 6-7 core (vrm.apc1 = PMH0110_I S2)  */
        { "VOLT_AMX0_MV", PMIC_08, 0xb000U }, /* CPU 0-5 SRAM (vrm.amx0 = PMH0110_I S8)  */
        { "VOLT_AMX1_MV", PMIC_08, 0xb300U }, /* CPU 6-7 SRAM (vrm.amx1 = PMH0110_I S9)  */
        { "VOLT_GFX_MV",  PMIC_05, 0x9b00U }, /* GPU core     (vrm.gfx  = PMH0110_F S1)  */
        { "VOLT_CX_MV",   PMIC_06, 0xa700U }, /* SoC CX       (vrm.cx   = PMH0110_G S5)  */
        { "VOLT_MX_MV",   PMIC_08, 0xb600U }, /* SoC MX       (vrm.mx   = PMH0110_I S10) */
    };

    if (!pmic_should_probe()) return;
    char dbg_root[PATH_MAX];
    if (!find_debugfs_root(dbg_root, sizeof(dbg_root))) return;

    for (size_t i = 0; i < PMIC_DEV_COUNT; ++i) {
        struct pmic_dev *dev = &ctx->devs[i];
        dev->regmap_id = dev_ids[i];
        char name_path[PATH_MAX], name[64];
        int l0 = snprintf(name_path, sizeof(name_path), "%s/regmap/%s/name", dbg_root, dev_ids[i]);
        int l1 = snprintf(dev->addr_path, sizeof(dev->addr_path), "%s/regmap/%s/address", dbg_root, dev_ids[i]);
        int l2 = snprintf(dev->count_path, sizeof(dev->count_path), "%s/regmap/%s/count", dbg_root, dev_ids[i]);
        int l3 = snprintf(dev->data_path, sizeof(dev->data_path), "%s/regmap/%s/data", dbg_root, dev_ids[i]);
        if (l0 <= 0 || (size_t)l0 >= sizeof(name_path) ||
            l1 <= 0 || (size_t)l1 >= sizeof(dev->addr_path) ||
            l2 <= 0 || (size_t)l2 >= sizeof(dev->count_path) ||
            l3 <= 0 || (size_t)l3 >= sizeof(dev->data_path)) {
            continue;
        }
        if (!read_text(name_path, name, sizeof(name)) || strcmp(name, "pmic-spmi") != 0) continue;
        struct stat st;
        if (stat(dev->data_path, &st) != 0 || !S_ISREG(st.st_mode)) continue;
        dev->ready = true;
        uint8_t revid[2] = {0, 0};
        if (!pmic_regmap_read_bytes(dev, 0x0104U, revid, 2) ||
            revid[0] != PMH0110_REVID_TYPE || revid[1] != PMH0110_REVID_SUBTYPE) {
            dev->ready = false;
        }
    }

    for (size_t i = 0; i < PMIC_RAIL_COUNT; ++i) {
        ctx->rails[i].key = rail_defs[i].key;
        ctx->rails[i].dev_index = rail_defs[i].dev_index;
        ctx->rails[i].base_addr = rail_defs[i].base_addr;
        const struct pmic_dev *dev = &ctx->devs[rail_defs[i].dev_index];
        if (!dev->ready) continue;
        uint8_t periph[2] = {0, 0};
        if (!pmic_regmap_read_bytes(dev, (uint16_t)(rail_defs[i].base_addr + 0x04U), periph, 2)) {
            continue;
        }
        if (periph[0] != PMH0110_SMPS_CTRL_TYPE || periph[1] != PMH0110_SMPS_CTRL_SUBTYPE) {
            continue;
        }
        ctx->rails[i].ready = true;
        struct pmic_reading probe;
        if (!pmic_read_rail_mv(ctx, i, &probe)) {
            ctx->rails[i].ready = false;
            continue;
        }
        ctx->any_ready = true;
    }
}

static void pmic_cleanup(const struct pmic_context *ctx) {
    for (size_t i = 0; i < PMIC_DEV_COUNT; ++i) {
        if (!ctx->devs[i].ready) continue;
        (void)write_text(ctx->devs[i].addr_path, "0x0\n");
        (void)write_text(ctx->devs[i].count_path, "1\n");
    }
}

struct cpu_states {
    uint32_t known;
    uint32_t online;
};

static struct cpu_states read_online_cpus(void) {
    char buf[128];
    struct cpu_states states = {0};
    if (read_text(SYSFS_CPU_ONLINE, buf, sizeof(buf)) && parse_cpu_list(buf, &states.online)) {
        states.known = ALL_CORES;
        return states;
    }
    for (unsigned int c = 0; c < MAX_CPU_CORES; ++c) {
        char path[PATH_MAX];
        uint64_t val;
        snprintf(path, sizeof(path), "%s/cpu%u/online", SYSFS_CPU_DIR, c);
        if (read_number(path, &val) && val <= 1) {
            states.known |= 1U << c;
            if (val) states.online |= 1U << c;
        }
    }
    return states;
}

static void read_proc_stat_cores(struct cpu_core_jiffies out[MAX_CPU_CORES]) {
    memset(out, 0, sizeof(*out) * MAX_CPU_CORES);
    FILE *fp = fopen(PROC_STAT, "r");
    if (!fp) return;
    char line[512];
    while (fgets(line, sizeof(line), fp)) {
        if (strncmp(line, "cpu", 3) != 0 || !isdigit((unsigned char)line[3])) continue;
        char *end = NULL;
        unsigned long id = strtoul(line + 3, &end, 10);
        if (id >= MAX_CPU_CORES || (*end != ' ' && *end != '\t')) continue;
        uint64_t fields[8] = {0};
        const char *p = end;
        size_t count = 0;
        while (*p && count < 8) {
            while (*p == ' ' || *p == '\t') ++p;
            if (!isdigit((unsigned char)*p)) break;
            fields[count++] = strtoull(p, &end, 10);
            p = end;
        }
        if (count >= 4) {
            /* user nice system idle iowait irq softirq steal */
            uint64_t idle_all = fields[3] + (count > 4 ? fields[4] : 0);
            uint64_t busy = fields[0] + fields[1] + fields[2] +
                            (count > 5 ? fields[5] : 0) +
                            (count > 6 ? fields[6] : 0) +
                            (count > 7 ? fields[7] : 0);
            out[id].busy = busy;
            out[id].total = busy + idle_all;
            out[id].valid = true;
        }
    }
    fclose(fp);
}

static size_t load_thermal_zones(const glob_t *zones, const char **out_dirs, size_t max_zones) {
    size_t cpu_count = 0;
    for (int pass = 0; pass < 2 && cpu_count == 0; ++pass) {
        for (size_t i = 0; i < zones->gl_pathc && cpu_count < max_zones; ++i) {
            char path[PATH_MAX], type[64];
            int length = snprintf(path, sizeof(path), "%s/type", zones->gl_pathv[i]);
            if (length < 0 || (size_t)length >= sizeof(path) ||
                !read_text(path, type, sizeof(type))) continue;
            bool match = pass == 0
                ? starts_with_ci(type, "cpu")
                : (starts_with_ci(type, "socd") || starts_with_ci(type, "nspss"));
            if (match) out_dirs[cpu_count++] = zones->gl_pathv[i];
        }
    }
    return cpu_count;
}

static bool emit_sample(const struct rail *rails, size_t count, const char *mid, const char *large,
                        const char *const *thermal_dirs, size_t thermal_count,
                        const struct pmic_context *pmic,
                        struct cpu_core_jiffies prev_cores[MAX_CPU_CORES], uint64_t now) {
    bool has_header = false;
    bool has_energy = false;
    for (size_t i = 0; i < count; ++i) {
        uint64_t energy, power;
        const struct rail *rail = &rails[i];
        if (!read_attribute(rail->directory, "energy_uj", &energy)) continue;
        if (!has_header) {
            printf("QPT_SAMPLE_NS=%" PRIu64, now);
            has_header = true;
        }
        has_energy = true;
        printf("\tQPT_RAIL=%s:%" PRIu64, rail->name, energy);
        if (read_attribute(rail->directory, "power_uw", &power)) {
            printf("\tQPT_POWER_UW=%s:%" PRIu64, rail->name, power);
        }
    }

    uint64_t cpu_mid = 0, cpu_large = 0, gpu = 0;
    struct pmic_reading volts[PMIC_RAIL_COUNT];
    memset(volts, 0, sizeof(volts));
    bool has_volt = false;

    /* Read each domain's frequency and PMIC voltage back-to-back (<100us) for tight correlation. */
    if (mid) read_attribute(mid, "scaling_cur_freq", &cpu_mid);
    if (pmic->any_ready) {
        if (pmic_read_rail_mv(pmic, RAIL_APC0, &volts[RAIL_APC0])) has_volt = true;
        if (pmic_read_rail_mv(pmic, RAIL_AMX0, &volts[RAIL_AMX0])) has_volt = true;
    }

    if (large) read_attribute(large, "scaling_cur_freq", &cpu_large);
    if (pmic->any_ready) {
        if (pmic_read_rail_mv(pmic, RAIL_APC1, &volts[RAIL_APC1])) has_volt = true;
        if (pmic_read_rail_mv(pmic, RAIL_AMX1, &volts[RAIL_AMX1])) has_volt = true;
    }

    read_number(GPU_CLOCK, &gpu);
    if (pmic->any_ready) {
        if (pmic_read_rail_mv(pmic, RAIL_GFX, &volts[RAIL_GFX])) has_volt = true;
        if (pmic_read_rail_mv(pmic, RAIL_CX, &volts[RAIL_CX])) has_volt = true;
        if (pmic_read_rail_mv(pmic, RAIL_MX, &volts[RAIL_MX])) has_volt = true;
    }

    if (!has_energy && !has_volt) {
        fprintf(stderr, "ERROR 无法读取 QPT 能量计数器或 PMIC 实时电压\n");
        return false;
    }
    if (!has_header) {
        printf("QPT_SAMPLE_NS=%" PRIu64, now);
    }

    printf("\tFREQ_CPU0_KHZ=%" PRIu64 "\tFREQ_CPU1_KHZ=%" PRIu64 "\tFREQ_GPU_HZ=%" PRIu64,
           cpu_mid, cpu_large, gpu);
    uint64_t max_temp = 0;
    bool has_temp = false;
    for (size_t i = 0; i < thermal_count; ++i) {
        uint64_t temp = 0;
        if (read_attribute(thermal_dirs[i], "temp", &temp) && temp >= 1000 && temp <= 130000) {
            if (!has_temp || temp > max_temp) max_temp = temp;
            has_temp = true;
        }
    }
    if (has_temp) printf("\tTEMP_CPU_MC=%" PRIu64, max_temp);
    if (has_volt) {
        for (size_t i = 0; i < PMIC_RAIL_COUNT; ++i) {
            if (volts[i].ok) {
                printf("\t%s=%u:%u", pmic->rails[i].key,
                       (unsigned int)volts[i].valid_mv, (unsigned int)volts[i].set_mv);
            }
        }
    }

    struct cpu_states cpus = read_online_cpus();
    struct cpu_core_jiffies curr_cores[MAX_CPU_CORES];
    read_proc_stat_cores(curr_cores);
    printf("\tCPU_CORES=");
    for (unsigned int c = 0; c < MAX_CPU_CORES; ++c) {
        if (c > 0) putchar(',');
        /* A /proc/stat entry is evidence of an online core only when sysfs is
         * unavailable. A missing entry alone is not evidence of an offline core. */
        if ((cpus.known & (1U << c)) && !(cpus.online & (1U << c))) {
            printf("off");
            curr_cores[c].valid = false;
        } else if (!(cpus.known & (1U << c)) && !curr_cores[c].valid) {
            printf("?");
        } else if (prev_cores[c].valid && curr_cores[c].valid &&
                   curr_cores[c].total > prev_cores[c].total &&
                   curr_cores[c].busy >= prev_cores[c].busy) {
            uint64_t dt = curr_cores[c].total - prev_cores[c].total;
            uint64_t db = curr_cores[c].busy - prev_cores[c].busy;
            unsigned int pct = (unsigned int)((db * 100U + dt / 2U) / dt);
            if (pct > 100U) pct = 100U;
            printf("%u", pct);
        } else {
            printf("on");
        }
        prev_cores[c] = curr_cores[c];
    }

    putchar('\n');
    return fflush(stdout) == 0;
}

static int monitor(const char *lease_path) {
    struct lease lease = { .path = lease_path };
    if (!lease_is_live(&lease) || !wait_until(0, !lease_path)) return 0;

    uint64_t enabled = 1;
    bool qpt_switch_present = true;
    if (!read_number(POWER_MONITOR "/enabled", &enabled)) {
        if (errno == ENOENT) {
            qpt_switch_present = false;
        } else {
            fprintf(stderr, "ERROR 无法读取 QPT 开关\n");
            return 1;
        }
    }
    if (qpt_switch_present && !enabled && !set_enabled("1\n")) {
        fprintf(stderr, "ERROR 无法开启 QPT 硬件功耗遥测\n");
        return 1;
    }

    glob_t zones = {0}, policies = {0}, thermals = {0};
    glob(POWER_MONITOR ":0:[0-9]*", 0, NULL, &zones);
    glob(CPU_POLICIES, 0, NULL, &policies);
    glob(THERMAL_ZONES, 0, NULL, &thermals);
    struct rail *rails = calloc(zones.gl_pathc, sizeof(*rails));
    size_t count = rails ? load_rails(&zones, rails) : 0;
    const char *mid = NULL, *large = NULL;
    pick_cpu_policies(&policies, &mid, &large);
    const char *thermal_dirs[MAX_THERMAL_ZONES];
    size_t thermal_count = load_thermal_zones(&thermals, thermal_dirs, MAX_THERMAL_ZONES);
    struct pmic_context pmic;
    pmic_init(&pmic);
    struct cpu_core_jiffies prev_cores[MAX_CPU_CORES];
    memset(prev_cores, 0, sizeof(prev_cores));

    int result = 0;
    while (!stopping && lease_is_live(&lease)) {
        uint64_t now = sample_time();
        if (!emit_sample(rails, count, mid, large, thermal_dirs, thermal_count, &pmic, prev_cores, now)) {
            result = stopping ? 0 : 1;
            break;
        }
        if (!wait_until(now + SECOND_NS, !lease_path)) break;
    }
    pmic_cleanup(&pmic);
    free(rails);
    globfree(&zones);
    globfree(&policies);
    globfree(&thermals);
    if (qpt_switch_present && !enabled && !set_enabled("0\n")) {
        fprintf(stderr, "ERROR 无法恢复 QPT 开关\n");
        result = 1;
    }
    return result;
}

int main(int argc, char **argv) {
    if (argc < 2 || argc > 3) {
        fprintf(stderr, "usage: vsetqpt LOCK [LEASE]\n");
        return 2;
    }
    int lock = open(argv[1], O_WRONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock < 0 || flock(lock, LOCK_EX | LOCK_NB) != 0) {
        fprintf(stderr, "ERROR 无法启动 QPT 采样，可能已有监测会话\n");
        if (lock >= 0) close(lock);
        return 1;
    }

    struct sigaction action = { .sa_handler = stop_monitor };
    sigemptyset(&action.sa_mask);
    sigaction(SIGTERM, &action, NULL);
    sigaction(SIGINT, &action, NULL);
    sigaction(SIGHUP, &action, NULL);
    sigaction(SIGPIPE, &action, NULL);
    int result = monitor(argc == 3 ? argv[2] : NULL);
    close(lock);
    return result;
}
