// Native Linux hidraw bridge for Android Head Tracker HID headsets (Sony WF/WH-1000XM5 etc.).
// Packaged as jniLibs/arm64-v8a/libhidtracker_helper.so and executed via root (su) by
// HeadTrackerSource so no extra package needs to be installed on the device.
//
// Line-oriented stdout protocol (flushed per line):
//   READY <device_name> <marker>
//   DESC <lowercase hex of raw HID report descriptor>
//   REPORT <lowercase hex of each input report frame>
//   ERROR <reason>
//
// On SIGTERM/SIGINT/SIGPIPE or stdin EOF, disables headset sensor reporting (0x01 0x00)
// before exiting so headset battery is not drained.

#include <linux/hidraw.h>
#include <poll.h>
#include <signal.h>
#include <sys/ioctl.h>
#include <fcntl.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace {

constexpr int kMaxHidrawDevices = 16;
constexpr const char* kHeadTrackerMarker = "#AndroidHeadTracker#";
constexpr uint8_t kFeatureDescReportId = 0x02;
constexpr uint8_t kFeatureCtrlReportId = 0x01;
// Bit 0: Reporting State = 1 (0x0841 All Events)
// Bit 1: Power State     = 1 (0x0851 D0 Full Power)
// Bits 2..7: Report Interval index = 0 (minimum interval, 40ms / 25Hz on XM5)
constexpr uint8_t kFeatureEnablePayload = 0x03;
// Bit 0: Reporting State = 0 (0x0840 No Events), Bit 1: 0 (0x0855 D4 Power Off)
constexpr uint8_t kFeatureDisablePayload = 0x00;
constexpr int kPollTimeoutMs = 200;
constexpr int kRearmIdleMs = 400;
constexpr int kMaxRearmAttempts = 3;
constexpr int kReadStallLimitMs = 2500;

std::atomic<bool> gStopRequested{false};

void onSignal(int) {
    gStopRequested.store(true);
}

std::string toHex(const uint8_t* data, size_t len) {
    static constexpr char kDigits[] = "0123456789abcdef";
    std::string out;
    out.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out.push_back(kDigits[(data[i] >> 4) & 0x0F]);
        out.push_back(kDigits[data[i] & 0x0F]);
    }
    return out;
}

std::string sanitizeToken(const char* raw) {
    if (!raw || raw[0] == '\0') return "unknown";
    std::string out;
    for (size_t i = 0; raw[i] != '\0' && i < 64; ++i) {
        const unsigned char c = static_cast<unsigned char>(raw[i]);
        if (c >= 0x21 && c <= 0x7E) {
            out.push_back(static_cast<char>(c));
        } else if (c == ' ') {
            out.push_back('_');
        }
    }
    return out.empty() ? "unknown" : out;
}

bool readReportDescriptor(int fd, std::vector<uint8_t>& outDesc) {
    int descSize = 0;
    if (ioctl(fd, HIDIOCGRDESCSIZE, &descSize) < 0 || descSize <= 0 || descSize > HID_MAX_DESCRIPTOR_SIZE) {
        return false;
    }
    struct hidraw_report_descriptor rdesc {};
    rdesc.size = static_cast<uint32_t>(descSize);
    if (ioctl(fd, HIDIOCGRDESC, &rdesc) < 0) {
        return false;
    }
    outDesc.assign(rdesc.value, rdesc.value + descSize);
    return true;
}

// Verify Android Head Tracker HID marker via Feature Report 0x02 (fallback: scan IDs 1..4).
bool readHeadTrackerMarker(int fd, std::string& outMarker) {
    const uint8_t candidateIds[] = {kFeatureDescReportId, 0x01, 0x03, 0x04};
    for (uint8_t reportId : candidateIds) {
        uint8_t buf[64] = {0};
        buf[0] = reportId;
        const int n = ioctl(fd, HIDIOCGFEATURE(sizeof(buf)), buf);
        if (n <= 1) {
            // Some kernels/devices require exact report length (40 bytes on XM5).
            uint8_t buf40[40] = {0};
            buf40[0] = reportId;
            const int n40 = ioctl(fd, HIDIOCGFEATURE(sizeof(buf40)), buf40);
            if (n40 <= 1) continue;
            std::string text(reinterpret_cast<const char*>(buf40 + 1), static_cast<size_t>(n40 - 1));
            const size_t pos = text.find(kHeadTrackerMarker);
            if (pos != std::string::npos) {
                size_t end = text.find('\0', pos);
                outMarker = text.substr(pos, end == std::string::npos ? std::string::npos : end - pos);
                return true;
            }
            continue;
        }
        std::string text(reinterpret_cast<const char*>(buf + 1), static_cast<size_t>(n - 1));
        const size_t pos = text.find(kHeadTrackerMarker);
        if (pos != std::string::npos) {
            size_t end = text.find('\0', pos);
            outMarker = text.substr(pos, end == std::string::npos ? std::string::npos : end - pos);
            return true;
        }
    }
    return false;
}

bool setReporting(int fd, uint8_t payload) {
    uint8_t cmd[2] = {kFeatureCtrlReportId, payload};
    return ioctl(fd, HIDIOCSFEATURE(sizeof(cmd)), cmd) >= 0;
}

bool openHeadTracker(int& outFd, std::string& outName, std::string& outMarker, std::vector<uint8_t>& outDesc) {
    char path[32];
    for (int i = 0; i < kMaxHidrawDevices; ++i) {
        std::snprintf(path, sizeof(path), "/dev/hidraw%d", i);
        const int fd = open(path, O_RDWR | O_CLOEXEC);
        if (fd < 0) continue;

        std::vector<uint8_t> desc;
        std::string marker;
        if (readReportDescriptor(fd, desc) && readHeadTrackerMarker(fd, marker)) {
            char rawName[128] = {0};
            if (ioctl(fd, HIDIOCGRAWNAME(sizeof(rawName) - 1), rawName) < 0) {
                std::snprintf(rawName, sizeof(rawName), "hidraw%d", i);
            }
            outFd = fd;
            outName = sanitizeToken(rawName);
            outMarker = sanitizeToken(marker.c_str());
            outDesc = std::move(desc);
            return true;
        }
        close(fd);
    }
    return false;
}

} // namespace

int main(int argc, char** argv) {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    setvbuf(stderr, nullptr, _IOLBF, 0);

    signal(SIGTERM, onSignal);
    signal(SIGINT, onSignal);
    signal(SIGPIPE, onSignal);

    const bool probeOnly = (argc > 1 && std::strcmp(argv[1], "--probe") == 0);

    int fd = -1;
    std::string deviceName;
    std::string marker;
    std::vector<uint8_t> desc;

    if (!openHeadTracker(fd, deviceName, marker, desc)) {
        std::printf("ERROR no_head_tracker_hidraw\n");
        return 2;
    }

    std::printf("READY %s %s\n", deviceName.c_str(), marker.c_str());
    std::printf("DESC %s\n", toHex(desc.data(), desc.size()).c_str());
    if (probeOnly) {
        close(fd);
        return 0;
    }

    if (!setReporting(fd, kFeatureEnablePayload)) {
        std::printf("ERROR enable_feature_failed errno=%d\n", errno);
        close(fd);
        return 3;
    }

    int idleMs = 0;
    int rearmAttempts = 0;
    bool everReceived = false;
    uint8_t buf[128];

    while (!gStopRequested.load()) {
        struct pollfd fds[2];
        fds[0].fd = fd;
        fds[0].events = POLLIN;
        fds[0].revents = 0;
        fds[1].fd = STDIN_FILENO;
        fds[1].events = POLLIN | POLLHUP | POLLERR;
        fds[1].revents = 0;

        const int pr = poll(fds, 2, kPollTimeoutMs);
        if (pr < 0) {
            if (errno == EINTR) continue;
            std::printf("ERROR poll_failed errno=%d\n", errno);
            break;
        }
        if (pr == 0) {
            idleMs += kPollTimeoutMs;
            if (everReceived && idleMs >= kRearmIdleMs && rearmAttempts < kMaxRearmAttempts &&
                (idleMs % kRearmIdleMs) == 0) {
                ++rearmAttempts;
                setReporting(fd, kFeatureEnablePayload);
            }
            if (idleMs >= kReadStallLimitMs) {
                std::printf("ERROR %s\n", everReceived ? "stream_stalled" : "no_initial_packet");
                break;
            }
            continue;
        }
        if (fds[1].revents & (POLLHUP | POLLERR)) {
            break;
        }
        if (fds[1].revents & POLLIN) {
            char tmp[32];
            const ssize_t sr = read(STDIN_FILENO, tmp, sizeof(tmp));
            if (sr <= 0) break;
        }
        if (fds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            std::printf("ERROR device_disconnected\n");
            break;
        }
        if (fds[0].revents & POLLIN) {
            const ssize_t n = read(fd, buf, sizeof(buf));
            if (n <= 0) {
                std::printf("ERROR read_eof errno=%d\n", errno);
                break;
            }
            everReceived = true;
            idleMs = 0;
            rearmAttempts = 0;
            if (std::printf("REPORT %s\n", toHex(buf, static_cast<size_t>(n)).c_str()) < 0) {
                break;
            }
        }
    }

    setReporting(fd, kFeatureDisablePayload);
    close(fd);
    return 0;
}
