// SegnoNightly: the one binary launchd starts for the nightly suite (a dedicated launcher instead of
// Full Disk Access for /bin/bash). macOS privacy (TCC) blocks launchd's /bin/bash from reading ~/Documents; the owner grants
// Full Disk Access to this app only, and the bash it starts runs as its child under that grant.
// Usage: SegnoNightly            run scripts/nightly-suite.sh (path fixed at build time)
//        SegnoNightly --check    only test that the script is readable (exit 0) or not (exit 1); runs nothing.
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#ifndef NIGHTLY_SCRIPT
#error "build with -DNIGHTLY_SCRIPT=\"/path/to/scripts/nightly-suite.sh\""
#endif

int main(int argc, char **argv) {
    FILE *f = fopen(NIGHTLY_SCRIPT, "r");
    if (!f) {
        fprintf(stderr, "SegnoNightly: cannot read the nightly script: %s (grant Full Disk Access to SegnoNightly.app)\n", strerror(errno));
        return 1;
    }
    fclose(f);
    if (argc > 1 && strcmp(argv[1], "--check") == 0) {
        printf("SegnoNightly: nightly script readable\n");
        return 0;
    }
    execl("/bin/bash", "/bin/bash", NIGHTLY_SCRIPT, (char *)NULL);
    fprintf(stderr, "SegnoNightly: cannot start /bin/bash: %s\n", strerror(errno));
    return 1;
}
