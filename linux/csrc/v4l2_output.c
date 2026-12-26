#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

/*
 * Scan /dev/video0../dev/video63 for a v4l2loopback device.
 * Prefers a device whose card label contains `preferred_label` (e.g. "Phone Camera").
 * Returns 1 if found (path written to `path_out`), 0 if none found.
 */
int svp_v4l2_find_loopback(const char *preferred_label, char *path_out, size_t path_cap) {
    char fallback[64] = {0};
    char candidate[64];

    for (int i = 0; i < 64; i++) {
        snprintf(candidate, sizeof(candidate), "/dev/video%d", i);
        int fd = open(candidate, O_RDWR | O_NONBLOCK);
        if (fd < 0) {
            continue;
        }

        struct v4l2_capability cap;
        memset(&cap, 0, sizeof(cap));
        int ok = ioctl(fd, VIDIOC_QUERYCAP, &cap);
        close(fd);
        if (ok < 0) {
            continue;
        }

        if (strcmp((const char *)cap.driver, "v4l2 loopback") != 0) {
            continue;
        }

        if (preferred_label && preferred_label[0] != '\0' &&
            strstr((const char *)cap.card, preferred_label) != NULL) {
            snprintf(path_out, path_cap, "%s", candidate);
            return 1;
        }

        if (fallback[0] == '\0') {
            snprintf(fallback, sizeof(fallback), "%s", candidate);
        }
    }

    if (fallback[0] != '\0') {
        snprintf(path_out, path_cap, "%s", fallback);
        return 1;
    }
    return 0;
}

int svp_v4l2_open(const char *path) {
    if (!path) return -1;
    return open(path, O_RDWR);
}

int svp_v4l2_configure_yuyv(
    int fd,
    uint32_t width,
    uint32_t height,
    uint32_t *actual_w,
    uint32_t *actual_h,
    uint32_t *sizeimage
) {
    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_OUTPUT;
    fmt.fmt.pix.width = width;
    fmt.fmt.pix.height = height;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
    fmt.fmt.pix.field = V4L2_FIELD_NONE;
    fmt.fmt.pix.bytesperline = width * 2u;
    fmt.fmt.pix.sizeimage = width * height * 2u;

    if (ioctl(fd, VIDIOC_S_FMT, &fmt) < 0) {
        return -1;
    }

    if (actual_w) *actual_w = fmt.fmt.pix.width;
    if (actual_h) *actual_h = fmt.fmt.pix.height;
    if (sizeimage) *sizeimage = fmt.fmt.pix.sizeimage;
    return 0;
}

int svp_v4l2_write_frame(int fd, const uint8_t *data, size_t len) {
    size_t written = 0;
    while (written < len) {
        ssize_t n = write(fd, data + written, len - written);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) {
            return -1;
        }
        written += (size_t)n;
    }
    return 0;
}

void svp_v4l2_close(int fd) {
    if (fd >= 0) {
        close(fd);
    }
}
