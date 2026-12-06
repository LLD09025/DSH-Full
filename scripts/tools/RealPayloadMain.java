import com.aifenduan.dshfull.host.PayloadPackageInstaller;
import com.aifenduan.dshfull.runtime.RuntimeInstaller;
import com.aifenduan.dshfull.runtime.RuntimeLayout;
import java.io.File;

public final class RealPayloadMain {
    public static void main(String[] args) throws Exception {
        File pkg = new File(args[0]);
        File base = new File(System.getProperty("dsh.verify.work", "/tmp/realpayload-test"));
        File root = new File(base, "runtime");
        File cache = new File(base, "cache");
        cache.mkdirs();
        long started = System.currentTimeMillis();
        PayloadPackageInstaller installer = new PayloadPackageInstaller(root, "arm64-v8a", 34, cache);
        final String[] last = new String[1];
        PayloadPackageInstaller.ImportResult result = installer.importPackage(pkg,
                new PayloadPackageInstaller.Progress() {
                    public void report(String stage, int percent, String detail) {
                        String line = percent + "% " + stage + (detail == null ? "" : " · " + detail);
                        if (!line.equals(last[0])) { System.out.println(line); last[0] = line; }
                    }
                });
        System.out.println("version=" + result.version + " files=" + result.filesExtracted
                + " bytes=" + result.bytesExtracted + " previous=" + result.previousVersion);
        RuntimeLayout layout = new RuntimeLayout(root);
        System.out.println("current=" + layout.currentVersion());
        File versionDir = layout.currentDir();
        System.out.println("versionDir=" + versionDir);
        System.out.println("node=" + new File(versionDir, "rootfs/opt/node/bin/node").isFile());
        System.out.println("dshBin=" + new File(versionDir, "rootfs/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js").isFile());
        System.out.println("profile=" + new File(versionDir, "rootfs/root/.dsh/profiles/dsh-full/package.json").isFile());
        System.out.println("payloadJson=" + new File(versionDir, "payload.json").isFile());
        System.out.println("elapsedMs=" + (System.currentTimeMillis() - started));
        System.out.println("DONE");
    }
}
