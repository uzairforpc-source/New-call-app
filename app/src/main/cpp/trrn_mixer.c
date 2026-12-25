/*
 * trrn_mixer.c — Minimal, zero-dependency ALSA control helper for rooted Android devices
 * (e.g. Infinix X6833B / MediaTek MT6789 Android 14) that ship without tinymix or amixer.
 *
 * Uses Linux kernel <sound/asound.h> ioctls directly on /dev/snd/controlC<card>.
 *
 * Usage:
 *   trrn_mixer -D <card>                              List all controls (tinymix-compatible)
 *   trrn_mixer -D <card> --get "<name>"               Read a single control
 *   trrn_mixer -D <card> "<name>" <val1> [val2...]    Set a control and verify readback
 */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <sound/asound.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/ioctl.h>
#include <unistd.h>

static int xioctl(int fd, unsigned long req, void *arg) {
    int r;
    do {
        r = ioctl(fd, req, arg);
    } while (r == -1 && errno == EINTR);
    return r;
}

static const char *type_name(snd_ctl_elem_type_t t) {
    switch (t) {
        case SNDRV_CTL_ELEM_TYPE_BOOLEAN:    return "BOOL";
        case SNDRV_CTL_ELEM_TYPE_INTEGER:    return "INT";
        case SNDRV_CTL_ELEM_TYPE_ENUMERATED: return "ENUM";
        case SNDRV_CTL_ELEM_TYPE_BYTES:      return "BYTE";
        case SNDRV_CTL_ELEM_TYPE_IEC958:     return "IEC958";
        case SNDRV_CTL_ELEM_TYPE_INTEGER64:  return "INT64";
        default:                             return "UNKNOWN";
    }
}

static int get_enum_item_name(int fd, const struct snd_ctl_elem_id *id, unsigned int idx, char *out, size_t out_len) {
    struct snd_ctl_elem_info info;
    memset(&info, 0, sizeof(info));
    info.id = *id;
    info.value.enumerated.item = idx;
    if (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info) < 0) {
        return -1;
    }
    snprintf(out, out_len, "%s", info.value.enumerated.name);
    return 0;
}

static int find_enum_index(int fd, const struct snd_ctl_elem_info *info, const char *arg, unsigned int *out_idx) {
    unsigned int items = info->value.enumerated.items;
    char item_name[128];
    unsigned int i;

    for (i = 0; i < items; i++) {
        if (get_enum_item_name(fd, &info->id, i, item_name, sizeof(item_name)) == 0) {
            if (strcasecmp(item_name, arg) == 0) {
                *out_idx = i;
                return 0;
            }
        }
    }

    char *end = NULL;
    long parsed = strtol(arg, &end, 10);
    if (end != arg && *end == '\0' && parsed >= 0 && (unsigned long)parsed < items) {
        *out_idx = (unsigned int)parsed;
        return 0;
    }
    return -1;
}

static void print_control_value(int fd, const struct snd_ctl_elem_info *info, const struct snd_ctl_elem_value *val, int list_enum_choices) {
    unsigned int i;
    unsigned int count = info->count;
    char item_name[128];

    switch (info->type) {
        case SNDRV_CTL_ELEM_TYPE_BOOLEAN:
            for (i = 0; i < count; i++) {
                if (i > 0) fputc(' ', stdout);
                fputs(val->value.integer.value[i] ? "On" : "Off", stdout);
            }
            break;

        case SNDRV_CTL_ELEM_TYPE_INTEGER:
            for (i = 0; i < count; i++) {
                if (i > 0) fputc(' ', stdout);
                printf("%ld", val->value.integer.value[i]);
            }
            if (list_enum_choices) {
                printf(" (range %ld->%ld)", info->value.integer.min, info->value.integer.max);
            }
            break;

        case SNDRV_CTL_ELEM_TYPE_INTEGER64:
            for (i = 0; i < count; i++) {
                if (i > 0) fputc(' ', stdout);
                printf("%lld", (long long)val->value.integer64.value[i]);
            }
            if (list_enum_choices) {
                printf(" (range %lld->%lld)",
                       (long long)info->value.integer64.min,
                       (long long)info->value.integer64.max);
            }
            break;

        case SNDRV_CTL_ELEM_TYPE_ENUMERATED: {
            if (list_enum_choices && count == 1) {
                unsigned int sel = val->value.enumerated.item[0];
                unsigned int items = info->value.enumerated.items;
                int has_space = 0;
                for (i = 0; i < items; i++) {
                    if (get_enum_item_name(fd, &info->id, i, item_name, sizeof(item_name)) == 0 &&
                        strchr(item_name, ' ') != NULL) {
                        has_space = 1;
                        break;
                    }
                }
                for (i = 0; i < items; i++) {
                    if (i > 0) fputs(has_space ? " | " : " ", stdout);
                    if (get_enum_item_name(fd, &info->id, i, item_name, sizeof(item_name)) == 0) {
                        if (i == sel) fputc('>', stdout);
                        fputs(item_name, stdout);
                    } else {
                        if (i == sel) fputc('>', stdout);
                        printf("%u", i);
                    }
                }
            } else {
                for (i = 0; i < count; i++) {
                    if (i > 0) fputc(' ', stdout);
                    unsigned int sel = val->value.enumerated.item[i];
                    if (get_enum_item_name(fd, &info->id, sel, item_name, sizeof(item_name)) == 0) {
                        fputs(item_name, stdout);
                    } else {
                        printf("%u", sel);
                    }
                }
            }
            break;
        }

        case SNDRV_CTL_ELEM_TYPE_BYTES: {
            unsigned int show = count < 16 ? count : 16;
            for (i = 0; i < show; i++) {
                if (i > 0) fputc(' ', stdout);
                printf("%02x", val->value.bytes.data[i]);
            }
            if (count > show) printf(" ... (%u bytes)", count);
            break;
        }

        default:
            fputs("(unsupported)", stdout);
            break;
    }
}

static int fetch_all_ids(int fd, struct snd_ctl_elem_id **out_ids, unsigned int *out_count) {
    struct snd_ctl_elem_list list;
    memset(&list, 0, sizeof(list));
    if (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_LIST, &list) < 0) {
        return -1;
    }
    if (list.count == 0) {
        *out_ids = NULL;
        *out_count = 0;
        return 0;
    }

    struct snd_ctl_elem_id *ids = (struct snd_ctl_elem_id *)calloc(list.count, sizeof(*ids));
    if (!ids) {
        errno = ENOMEM;
        return -1;
    }

    list.offset = 0;
    list.space = list.count;
    list.pids = ids;
    if (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_LIST, &list) < 0) {
        free(ids);
        return -1;
    }

    *out_ids = ids;
    *out_count = list.used;
    return 0;
}

static int find_control_by_name(int fd, const struct snd_ctl_elem_id *ids, unsigned int count,
                                const char *target, struct snd_ctl_elem_info *out_info) {
    unsigned int i;
    int match_index = -1;

    /* Prefer exact case-sensitive match, fallback to case-insensitive. */
    for (i = 0; i < count; i++) {
        const char *name = (const char *)ids[i].name;
        if (strcmp(name, target) == 0) {
            match_index = (int)i;
            break;
        }
        if (match_index < 0 && strcasecmp(name, target) == 0) {
            match_index = (int)i;
        }
    }

    if (match_index < 0) {
        return -1;
    }

    memset(out_info, 0, sizeof(*out_info));
    out_info->id = ids[match_index];
    if (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, out_info) < 0) {
        return -2;
    }
    return 0;
}

static int list_controls(int fd, int card) {
    struct snd_ctl_elem_id *ids = NULL;
    unsigned int count = 0;
    if (fetch_all_ids(fd, &ids, &count) < 0) {
        fprintf(stderr, "ERR: ELEM_LIST failed on card %d: %s\n", card, strerror(errno));
        return 1;
    }

    printf("Number of controls: %u\n", count);
    printf("ctl\ttype\tnum\tname                                     value\n");
    unsigned int i;
    for (i = 0; i < count; i++) {
        struct snd_ctl_elem_info info;
        struct snd_ctl_elem_value val;
        memset(&info, 0, sizeof(info));
        memset(&val, 0, sizeof(val));
        info.id = ids[i];
        if (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_INFO, &info) < 0) {
            continue;
        }
        val.id = info.id;
        int has_val = (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &val) == 0);
        printf("%u\t%s\t%u\t%-40s ",
               info.id.numid,
               type_name(info.type),
               info.count,
               (const char *)info.id.name);
        if (has_val) {
            print_control_value(fd, &info, &val, 1);
        } else {
            printf("(unreadable: %s)", strerror(errno));
        }
        fputc('\n', stdout);
    }

    free(ids);
    return 0;
}

static int parse_bool(const char *s, long *out) {
    if (strcasecmp(s, "on") == 0 || strcasecmp(s, "true") == 0 ||
        strcasecmp(s, "enable") == 0 || strcasecmp(s, "enabled") == 0 || strcmp(s, "1") == 0) {
        *out = 1;
        return 0;
    }
    if (strcasecmp(s, "off") == 0 || strcasecmp(s, "false") == 0 ||
        strcasecmp(s, "disable") == 0 || strcasecmp(s, "disabled") == 0 || strcmp(s, "0") == 0) {
        *out = 0;
        return 0;
    }
    return -1;
}

static int get_control(int fd, int card, const char *name) {
    struct snd_ctl_elem_id *ids = NULL;
    unsigned int count = 0;
    if (fetch_all_ids(fd, &ids, &count) < 0) {
        fprintf(stderr, "ERR: ELEM_LIST failed on card %d: %s\n", card, strerror(errno));
        return 1;
    }
    struct snd_ctl_elem_info info;
    int rc = find_control_by_name(fd, ids, count, name, &info);
    free(ids);
    if (rc < 0) {
        fprintf(stderr, "ERR: control not found: %s\n", name);
        return 2;
    }

    struct snd_ctl_elem_value val;
    memset(&val, 0, sizeof(val));
    val.id = info.id;
    if (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &val) < 0) {
        fprintf(stderr, "ERR: read failed for %s: %s\n", name, strerror(errno));
        return 3;
    }

    print_control_value(fd, &info, &val, 0);
    fputc('\n', stdout);
    return 0;
}

static int set_control(int fd, int card, const char *name, int nvals, char **vals) {
    struct snd_ctl_elem_id *ids = NULL;
    unsigned int count = 0;
    if (fetch_all_ids(fd, &ids, &count) < 0) {
        fprintf(stderr, "ERR: ELEM_LIST failed on card %d: %s\n", card, strerror(errno));
        return 1;
    }
    struct snd_ctl_elem_info info;
    int rc = find_control_by_name(fd, ids, count, name, &info);
    free(ids);
    if (rc < 0) {
        fprintf(stderr, "ERR: control not found: %s\n", name);
        return 2;
    }

    struct snd_ctl_elem_value val;
    memset(&val, 0, sizeof(val));
    val.id = info.id;
    /* Read existing value first so untouched channels retain valid state. */
    (void)xioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &val);

    unsigned int i;
    switch (info.type) {
        case SNDRV_CTL_ELEM_TYPE_BOOLEAN:
            for (i = 0; i < info.count; i++) {
                const char *arg = (i < (unsigned int)nvals) ? vals[i] : vals[0];
                long bv = 0;
                if (parse_bool(arg, &bv) < 0) {
                    fprintf(stderr, "ERR: invalid BOOL '%s' for %s\n", arg, name);
                    return 4;
                }
                val.value.integer.value[i] = bv;
            }
            break;

        case SNDRV_CTL_ELEM_TYPE_INTEGER:
            for (i = 0; i < info.count; i++) {
                const char *arg = (i < (unsigned int)nvals) ? vals[i] : vals[0];
                char *end = NULL;
                long iv = strtol(arg, &end, 10);
                if (end == arg || *end != '\0') {
                    fprintf(stderr, "ERR: invalid INT '%s' for %s\n", arg, name);
                    return 4;
                }
                if (iv < info.value.integer.min) iv = info.value.integer.min;
                if (iv > info.value.integer.max) iv = info.value.integer.max;
                val.value.integer.value[i] = iv;
            }
            break;

        case SNDRV_CTL_ELEM_TYPE_INTEGER64:
            for (i = 0; i < info.count; i++) {
                const char *arg = (i < (unsigned int)nvals) ? vals[i] : vals[0];
                char *end = NULL;
                long long iv = strtoll(arg, &end, 10);
                if (end == arg || *end != '\0') {
                    fprintf(stderr, "ERR: invalid INT64 '%s' for %s\n", arg, name);
                    return 4;
                }
                if (iv < info.value.integer64.min) iv = info.value.integer64.min;
                if (iv > info.value.integer64.max) iv = info.value.integer64.max;
                val.value.integer64.value[i] = iv;
            }
            break;

        case SNDRV_CTL_ELEM_TYPE_ENUMERATED:
            for (i = 0; i < info.count; i++) {
                const char *arg = (i < (unsigned int)nvals) ? vals[i] : vals[0];
                unsigned int idx = 0;
                if (find_enum_index(fd, &info, arg, &idx) < 0) {
                    fprintf(stderr, "ERR: invalid ENUM '%s' for %s\n", arg, name);
                    return 4;
                }
                val.value.enumerated.item[i] = idx;
            }
            break;

        default:
            fprintf(stderr, "ERR: unsupported control type %s for %s\n", type_name(info.type), name);
            return 5;
    }

    if (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_WRITE, &val) < 0) {
        fprintf(stderr, "ERR: write failed for %s: %s\n", name, strerror(errno));
        return 6;
    }

    /* Immediately read back to confirm the kernel driver accepted and held the change. */
    struct snd_ctl_elem_value check;
    memset(&check, 0, sizeof(check));
    check.id = info.id;
    int read_ok = (xioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &check) == 0);
    int matched = read_ok;
    if (read_ok) {
        for (i = 0; i < info.count; i++) {
            if (info.type == SNDRV_CTL_ELEM_TYPE_BOOLEAN || info.type == SNDRV_CTL_ELEM_TYPE_INTEGER) {
                if (check.value.integer.value[i] != val.value.integer.value[i]) {
                    matched = 0;
                    break;
                }
            } else if (info.type == SNDRV_CTL_ELEM_TYPE_INTEGER64) {
                if (check.value.integer64.value[i] != val.value.integer64.value[i]) {
                    matched = 0;
                    break;
                }
            } else if (info.type == SNDRV_CTL_ELEM_TYPE_ENUMERATED) {
                if (check.value.enumerated.item[i] != val.value.enumerated.item[i]) {
                    matched = 0;
                    break;
                }
            }
        }
    }

    if (matched) {
        printf("OK: %s=", (const char *)info.id.name);
        print_control_value(fd, &info, &check, 0);
        fputc('\n', stdout);
        return 0;
    }

    fprintf(stderr, "MISMATCH: %s readback=", (const char *)info.id.name);
    if (read_ok) {
        print_control_value(fd, &info, &check, 0);
    } else {
        fputs("(read failed)", stderr);
    }
    fputc('\n', stderr);
    return 7;
}

int main(int argc, char **argv) {
    int card = 0;
    int argi = 1;

    if (argi + 1 < argc && strcmp(argv[argi], "-D") == 0) {
        char *end = NULL;
        long c = strtol(argv[argi + 1], &end, 10);
        if (end == argv[argi + 1] || *end != '\0' || c < 0 || c > 32) {
            fprintf(stderr, "ERR: invalid card '%s'\n", argv[argi + 1]);
            return 1;
        }
        card = (int)c;
        argi += 2;
    }

    char dev_path[64];
    snprintf(dev_path, sizeof(dev_path), "/dev/snd/controlC%d", card);
    int fd = open(dev_path, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        fprintf(stderr, "ERR: cannot open %s: %s\n", dev_path, strerror(errno));
        return 1;
    }

    int rc;
    if (argi >= argc) {
        rc = list_controls(fd, card);
    } else if (strcmp(argv[argi], "--get") == 0 && argi + 1 < argc) {
        rc = get_control(fd, card, argv[argi + 1]);
    } else if (argi + 1 < argc) {
        rc = set_control(fd, card, argv[argi], argc - (argi + 1), &argv[argi + 1]);
    } else {
        rc = get_control(fd, card, argv[argi]);
    }

    close(fd);
    return rc;
}
