package io.github.segno_app.buildinfo;

/** Build metadata also works in source archives and on machines without git. */
public final class GitBuildInfo {
    public interface Git { String run(String... args) throws Exception; }
    public final String commit, describe, tag, count;
    public GitBuildInfo(Git git) {
        commit = read(git, "rev-parse", "--short=12", "HEAD");
        // "main b01fa13a": branch and short commit, never a describe on old tags. "-dirty" only when tracked source
        // differs; uncommitted design/ edits don't count.
        String branch = read(git, "rev-parse", "--abbrev-ref", "HEAD");
        String shortCommit = read(git, "rev-parse", "--short=8", "HEAD");
        String changes = read(git, "status", "--porcelain", "--untracked-files=no", "--", ".", ":(exclude)design");
        boolean dirty = !changes.equals("unknown");
        describe = "unknown".equals(shortCommit) ? "unknown" : (("unknown".equals(branch) ? "" : branch + " ") + shortCommit + (dirty ? "-dirty" : ""));
        tag = read(git, "describe", "--tags", "--exact-match", "HEAD");
        count = read(git, "rev-list", "--count", "HEAD");
    }
    private static String read(Git git, String... args) {
        try { String value = git.run(args).trim(); return value.isEmpty() ? "unknown" : value; }
        catch (Exception unavailable) { return "unknown"; }
    }
    public int debugVersionCode(int fallback) {
        try { int n = Integer.parseInt(count); return n > 0 ? n : fallback; }
        catch (NumberFormatException invalid) { return fallback; }
    }
}
