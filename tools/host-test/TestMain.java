package app.smooth;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

/**
 * Host JVM tests for the pure-Java engine (VideoProbe, ScanEngine, Ledger,
 * CompressPlanner). No Android classes. Run:
 *
 *   javac -d /tmp/hostcheck/classes \
 *     app/src/main/java/app/smooth/{VideoProbe,ScanEngine,Ledger,CompressPlanner,FolderEntry,EncoderDiagnostics,AppLog}.java \
 *     tools/host-test/TestMain.java
 *   java -Dfixtures=$PWD/tools/host-test/fixtures -cp /tmp/hostcheck/classes app.smooth.TestMain
 */
public final class TestMain {
    private static int passed = 0, failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) { passed++; System.out.println("PASS " + name + "  " + detail); }
        else { failed++; System.out.println("FAIL " + name + "  " + detail); }
    }

    public static void main(String[] args) throws Exception {
        String fx = System.getProperty("fixtures", "tools/host-test/fixtures");
        File big = new File(fx, "big.mp4");
        File small = new File(fx, "small.mp4");
        File rotated = new File(fx, "rotated.mp4");
        check("fixtures present", big.isFile() && small.isFile(), "dir=" + fx);
        if (!big.isFile()) { System.out.println("run tools/make_fixtures.sh first"); System.exit(2); }

        // ---- VideoProbe on big.mp4
        VideoProbe p = VideoProbe.probe(big);
        check("probe big non-null", p != null, "size=" + big.length());
        if (p != null) {
            check("probe big dims 1280x720", p.width == 1280 && p.height == 720, p.width + "x" + p.height);
            check("probe big duration ~8s", p.durationMs > 7000 && p.durationMs < 9000, p.durationMs + "ms");
            check("probe big codec avc1", "avc1".equals(p.videoCodec), String.valueOf(p.videoCodec));
            check("probe big audio mp4a", "mp4a".equals(p.audioCodec), String.valueOf(p.audioCodec));
            check("probe big bitrate ~6Mbps", p.bitrateBps > 5_000_000 && p.bitrateBps < 7_500_000,
                    (p.bitrateBps / 1000) + " kbps");
            check("probe big rotation 0", p.rotation == 0, "rot=" + p.rotation);
        }

        VideoProbe ps = VideoProbe.probe(small);
        check("probe small 320x240/3s", ps != null && ps.width == 320 && ps.height == 240
                && ps.durationMs > 2500 && ps.durationMs < 3500,
                ps == null ? "null" : ps.width + "x" + ps.height + " " + ps.durationMs + "ms");

        VideoProbe pr = VideoProbe.probe(rotated);
        check("probe rotated rotation 90", pr != null && pr.rotation == 90,
                pr == null ? "null" : "rot=" + pr.rotation + " " + pr.width + "x" + pr.height
                        + " display=" + (pr == null ? "-" : pr.displayWidth() + "x" + pr.displayHeight()));

        // ---- ScanEngine over a temp tree
        File root = Files.createTempDirectory("smooth-scan").toFile();
        File sub = new File(root, "Instagram");
        sub.mkdirs();
        copy(big, new File(sub, "reel_big.mp4"));
        copy(big, new File(root, "clip_big.mp4"));
        copy(small, new File(root, "tiny.mp4"));
        new File(root, "notes.txt").createNewFile();
        // a "compressed output" shape: same name family, small size - below min anyway
        List<ScanEngine.Candidate> cands = ScanEngine.scanFileFolder(
                root, "test", "fs:" + root, 1_000_000, 4, 500);
        check("scan finds 2 big, skips tiny+txt", cands.size() == 2, "found=" + cands.size());
        check("scan sorted by size desc", cands.size() != 2 || cands.get(0).size >= cands.get(1).size,
                cands.isEmpty() ? "empty" : cands.get(0).name + " " + cands.get(0).size);
        ScanEngine.probeCandidate(cands.isEmpty() ? null : cands.get(0));
        check("scan probe attached", !cands.isEmpty() && cands.get(0).probe != null
                && cands.get(0).probe.width == 1280, cands.isEmpty() ? "n/a" : String.valueOf(cands.get(0).probe));

        // ---- Ledger round-trip (incl. tab/newline/backslash in path)
        File lf = new File(root, "ledger.txt");
        Ledger ledger = new Ledger(lf);
        Ledger.Entry e = new Ledger.Entry();
        e.status = Ledger.Status.COMPRESSED;
        e.createdAt = 1_700_000_000_000L;
        e.origSize = 6_130_607L;
        e.newSize = 1_900_000L;
        e.durationMs = 8000;
        e.origPath = "/sdcard/Download/weird\tname\nline.mp4";
        e.newPath = "/sdcard/Download/out.mp4";
        e.name = "weird\tname.mp4";
        e.plan = "720p · 1.8 Mbps";
        e.error = "";
        ledger.add(e);
        Ledger.Entry fail = new Ledger.Entry();
        fail.status = Ledger.Status.FAILED;
        fail.createdAt = 1_700_000_100_000L;
        fail.origSize = 12345;
        fail.origPath = "/x.mp4";
        fail.name = "x.mp4";
        fail.error = "extractor: Failed to instantiate extractor.";
        ledger.add(fail);

        Ledger reloaded = new Ledger(lf);
        reloaded.load();
        List<Ledger.Entry> entries = reloaded.entries();
        check("ledger round-trip count", entries.size() == 2, "n=" + entries.size());
        Ledger.Entry back = null;
        for (Ledger.Entry x : entries) if (x.status == Ledger.Status.COMPRESSED) back = x;
        check("ledger escapes tabs/newlines", back != null
                && back.origPath.equals(e.origPath) && back.name.equals(e.name)
                && back.origSize == e.origSize && back.newSize == e.newSize,
                back == null ? "missing" : back.origPath.replace("\n", "\\n").replace("\t", "\\t"));
        check("ledger totalSaved", reloaded.totalSaved() == e.origSize - e.newSize,
                String.valueOf(reloaded.totalSaved()));
        check("ledger knows() suppresses handled",
                reloaded.knows(e.origPath, e.origSize) && !reloaded.knows(e.origPath, 999),
                "knows orig=" + reloaded.knows(e.origPath, e.origSize));
        check("ledger isOurOutput", reloaded.isOurOutput(e.newPath, e.newSize), e.newPath);

        // tombstone: delete -> DELETED entry still remembers
        Ledger.Entry tomb = new Ledger.Entry();
        tomb.status = Ledger.Status.DELETED;
        tomb.createdAt = e.createdAt;
        tomb.origSize = e.origSize; tomb.newSize = e.newSize;
        tomb.origPath = e.origPath; tomb.newPath = e.newPath; tomb.name = e.name;
        reloaded.remove(back);
        reloaded.add(tomb);
        Ledger re2 = new Ledger(lf); re2.load();
        boolean hasTomb = false;
        for (Ledger.Entry x : re2.entries()) if (x.status == Ledger.Status.DELETED && x.name.equals(e.name)) hasTomb = true;
        check("ledger tombstone remembers deleted", hasTomb, "count=" + re2.entries().size());
        check("ledger knows() ignores tombstone (re-download resurfaces)",
                !re2.knows(e.origPath, e.origSize), "");

        // ---- CompressPlanner
        if (p != null) {
            CompressPlanner.Plan bal = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.BALANCED, 50, 10);
            check("plan balanced dims <=1280 long side", Math.max(bal.width, bal.height) <= 1280
                    && bal.width <= 1280, bal.width + "x" + bal.height);
            check("plan balanced shrinks", bal.willShrink && bal.estOutBytes < big.length(),
                    CompressPlanner.Fmt.size(bal.estOutBytes) + " vs " + CompressPlanner.Fmt.size(big.length()));
            check("plan balanced even dims", bal.width % 2 == 0 && bal.height % 2 == 0, bal.width + "x" + bal.height);

            CompressPlanner.Plan smallPlan = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.SMALLER, 50, 10);
            check("plan smaller caps 854", Math.max(smallPlan.width, smallPlan.height) <= 854
                    && smallPlan.estOutBytes < bal.estOutBytes,
                    smallPlan.width + "x" + smallPlan.height + " " + CompressPlanner.Fmt.size(smallPlan.estOutBytes));

            CompressPlanner.Plan r480 = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.RES_480, 50, 10);
            check("plan RES_480 caps 854", Math.max(r480.width, r480.height) <= 854
                    && r480.width % 2 == 0 && r480.height % 2 == 0,
                    r480.width + "x" + r480.height + " " + CompressPlanner.Fmt.size(r480.estOutBytes));

            CompressPlanner.Plan r1080 = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.RES_1080, 50, 10);
            check("plan RES_1080 never upscales 720p source", r1080.width == 1280 && r1080.height == 720
                    && r1080.estOutBytes > bal.estOutBytes,
                    r1080.width + "x" + r1080.height + " " + CompressPlanner.Fmt.size(r1080.estOutBytes));

            CompressPlanner.Plan lossless = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.LOSSLESS, 50, 10);
            check("plan near-lossless keeps res + CQ + no shrink claim", lossless.width == 1280 && lossless.height == 720
                    && lossless.preferCq && !lossless.willShrink
                    && lossless.summary.contains("near-lossless"),
                    lossless.summary);

            CompressPlanner.Plan pct = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.PERCENT, 30, 10);
            double ratio = big.length() > 0 ? (double) pct.estOutBytes / big.length() : -1;
            check("plan percent 30 ~30% size", ratio > 0.20 && ratio < 0.45,
                    "ratio=" + String.format("%.2f", ratio) + " est=" + CompressPlanner.Fmt.size(pct.estOutBytes));

            CompressPlanner.Plan tgt = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.TARGET_SIZE, 50, 2);
            check("plan target 2MB est <= ~2.6MB", tgt.estOutBytes <= 2_600_000,
                    CompressPlanner.Fmt.size(tgt.estOutBytes) + " vbitrate=" + tgt.videoBitrate);

            CompressPlanner.Plan unknown = CompressPlanner.plan(null, 5_000_000, CompressPlanner.Mode.BALANCED, 50, 10);
            check("plan unknown-probe safe default", unknown.width > 0 && unknown.height > 0
                    && unknown.videoBitrate > 0, unknown.width + "x" + unknown.height + " " + unknown.videoBitrate);
        }

        // ---- CUSTOM named presets
        CustomPreset cp720 = new CustomPreset("Reels 720", 1280, 1500, CustomPreset.CODEC_H264, 30);
        CompressPlanner.Plan cp = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.CUSTOM, 50, 10, cp720);
        check("plan custom cap+explicit bitrate",
                Math.max(cp.width, cp.height) <= 1280 && cp.videoBitrate == 1_500_000
                        && !cp.preferVbr && !cp.preferCq,
                cp.width + "x" + cp.height + " br=" + cp.videoBitrate + " vbr=" + cp.preferVbr);
        check("plan custom summary names preset", cp.summary.contains("Reels 720")
                && !cp.summary.contains("near-lossless"), cp.summary);

        CustomPreset cpOrig = new CustomPreset("Orig Auto", 0, 0, CustomPreset.CODEC_HEVC, 0);
        CompressPlanner.Plan cpo = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.CUSTOM, 50, 10, cpOrig);
        check("plan custom orig res + auto bitrate VBR",
                cpo.width == 1280 && cpo.height == 720 && cpo.preferVbr && cpo.videoBitrate > 0,
                cpo.width + "x" + cpo.height + " " + cpo.summary);

        CompressPlanner.Plan cpn = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.CUSTOM, 50, 10, null);
        check("plan custom no-preset fallback safe", cpn.width > 0 && cpn.height > 0 && cpn.videoBitrate > 0,
                cpn.width + "x" + cpn.height + " " + cpn.videoBitrate);

        check("preset labels specific", cp720.capLabel().equals("720p (1280px)")
                && cp720.bitrateLabel().startsWith("1.5") && cp720.codecLabel().equals("H.264")
                && cp720.fpsLabel().equals("30 fps"), cp720.describe());
        check("preset labels auto", cpOrig.capLabel().equals("Original")
                && cpOrig.bitrateLabel().equals("Auto (from source)") && cpOrig.codecLabel().equals("HEVC")
                && cpOrig.fpsLabel().equals("Original"), cpOrig.describe());

        int[] fit = CompressPlanner.fitDims(1080, 1920, 1280);
        check("fitDims portrait 1080x1920 cap1280", fit[0] == 720 && fit[1] == 1280, fit[0] + "x" + fit[1]);
        int[] fitSmall = CompressPlanner.fitDims(320, 240, 1280);
        check("fitDims never upscales", fitSmall[0] == 320 && fitSmall[1] == 240, fitSmall[0] + "x" + fitSmall[1]);

        // ---- v1.3.1 encoder diagnostics (pure int[] logic, no android.*)
        check("colour format prefers flexible",
                EncoderDiagnostics.pickColorFormat(new int[]{19, 21, 0x7F420888}) == 0x7F420888,
                "flexible wins over planar/semi-planar");
        check("colour format falls back to semi-planar",
                EncoderDiagnostics.pickColorFormat(new int[]{19, 21}) == 21, "no flexible -> NV12");
        check("colour format falls back to planar",
                EncoderDiagnostics.pickColorFormat(new int[]{0x7F000789, 19}) == 19, "I420 when that is all");
        check("colour format empty -> flexible",
                EncoderDiagnostics.pickColorFormat(new int[0]) == EncoderDiagnostics.CF_FLEXIBLE, "empty list");
        check("colour format unknown -> flexible",
                EncoderDiagnostics.pickColorFormat(new int[]{0x7F000789}) == EncoderDiagnostics.CF_FLEXIBLE,
                "0x7f000789 only");
        check("colour format names",
                EncoderDiagnostics.colorFormatName(EncoderDiagnostics.CF_FLEXIBLE).equals("flexible")
                        && EncoderDiagnostics.colorFormatName(21).equals("semi-planar")
                        && EncoderDiagnostics.colorFormatName(19).equals("planar")
                        && EncoderDiagnostics.colorFormatName(0x7F000789).equals("0x7f000789"), "names");
        check("colour format list",
                EncoderDiagnostics.colorFormatList(new int[]{0x7F420888, 21}).equals("flexible,semi-planar")
                        && EncoderDiagnostics.colorFormatList(null).equals("none"), "list");

        String noFrames = EncoderDiagnostics.noFramesMessage(
                "c2.qti.avc.encoder", "video/avc", EncoderDiagnostics.CF_FLEXIBLE,
                1280, 720, 2_000_000, 30, 0, 0, 0, false, false, 0);
        check("no-frames message keeps retry prefix",
                noFrames.startsWith(EncoderDiagnostics.NO_FRAMES)
                        && EncoderDiagnostics.shouldRetry(noFrames), noFrames);
        check("no-frames message carries diagnostics",
                noFrames.contains("fed=0") && noFrames.contains("out=0")
                        && noFrames.contains("1280x720") && noFrames.contains("@2000000bps")
                        && noFrames.contains("fps=30") && noFrames.contains("pass=0")
                        && noFrames.contains("muxStarted=false"), "all fields present");
        check("retry ignores non-encoder failures",
                !EncoderDiagnostics.shouldRetry("decoder produced no video frames")
                        && !EncoderDiagnostics.shouldRetry("extractor: Failed to instantiate extractor.")
                        && !EncoderDiagnostics.shouldRetry(null), "only the no-frames string retries");
        check("retry fires when frames were fed but not muxed",
                EncoderDiagnostics.shouldRetry(EncoderDiagnostics.noFramesMessage(
                        "OMX.qcom.video.encoder.avc", "video/avc", EncoderDiagnostics.CF_SEMIPLANAR,
                        1920, 1080, 4_000_000, 30, 0, 240, 0, false, true, 0)),
                "fed=240 out=0");

        // ---- v1.4.0 encoder attempt ladder (pure logic)
        java.util.List<EncoderDiagnostics.Attempt> atts = EncoderDiagnostics.attemptsFor(
                "video/avc", new int[]{0x7F420888, 21, 19});
        check("attempt ladder order flexible->semi->planar->plain",
                atts.size() == 5
                        && atts.get(0).label().equals("flexible-image/rich")
                        && atts.get(1).label().equals("semi-planar-byte/rich")
                        && atts.get(2).label().equals("planar-byte/rich")
                        && atts.get(3).label().equals("flexible-image/plain")
                        && atts.get(4).label().equals("semi-planar-byte/plain"),
                atts.toString());
        java.util.List<EncoderDiagnostics.Attempt> semiOnly = EncoderDiagnostics.attemptsFor(
                "video/avc", new int[]{21});
        check("attempt ladder semi-planar only",
                semiOnly.size() == 2 && semiOnly.get(0).colorFormat == 21 && !semiOnly.get(0).imageInput
                        && semiOnly.get(1).plain,
                semiOnly.toString());
        check("attempt ladder unknown formats guesses all",
                EncoderDiagnostics.attemptsFor("video/hevc", null).size() == 5, "null advertised");
        check("attempt ladder exotic formats still guess",
                EncoderDiagnostics.attemptsFor("video/avc", new int[]{0x7F000789}).size() == 4,
                "flexible+semi rich/plain guesses");
        check("cq quality maps crf 0->hi 51->lo",
                EncoderDiagnostics.cqQualityForCrf(0, 0, 100) == 100
                        && EncoderDiagnostics.cqQualityForCrf(51, 0, 100) == 0
                        && EncoderDiagnostics.cqQualityForCrf(23, 0, 100) == 55
                        && EncoderDiagnostics.cqQualityForCrf(99, 10, 60) == 10
                        && EncoderDiagnostics.cqQualityForCrf(0, 10, 60) == 60,
                "crf23/100=" + EncoderDiagnostics.cqQualityForCrf(23, 0, 100));
        check("monotonic pts fixes repeats and rewinds",
                EncoderDiagnostics.monotonicPts(-1, 5000, 30) == 5000
                        && EncoderDiagnostics.monotonicPts(5000, 6000, 30) == 6000
                        && EncoderDiagnostics.monotonicPts(5000, 5000, 30) == 38333
                        && EncoderDiagnostics.monotonicPts(5000, 4000, 30) == 38333,
                "step=33333us at 30fps");
        check("attempt failure predicate",
                EncoderDiagnostics.isAttemptFailure(noFrames)
                        && EncoderDiagnostics.isAttemptFailure("encoder configure (video/avc) failed: x")
                        && EncoderDiagnostics.isAttemptFailure("encoder input buffer too small: 1 < 2")
                        && EncoderDiagnostics.isAttemptFailure("muxer start failed: x")
                        && !EncoderDiagnostics.isAttemptFailure("extractor: Failed to instantiate extractor.")
                        && !EncoderDiagnostics.isAttemptFailure("decoder produced no video frames")
                        && !EncoderDiagnostics.isAttemptFailure(null),
                "ladder moves only on attempt-scoped failures");
        String nf2 = EncoderDiagnostics.noFramesMessage(
                "c2.qti.avc.encoder", "video/avc", EncoderDiagnostics.CF_SEMIPLANAR, "semi-planar-byte/rich",
                854, 480, 250_000, 24, 817, 0, 1, 0, true, false, true, 22533);
        check("no-frames message v1.4.0 fields",
                nf2.startsWith(EncoderDiagnostics.NO_FRAMES)
                        && nf2.contains("semi-planar-byte/rich") && nf2.contains("fed=817")
                        && nf2.contains("encOut=1") && nf2.contains("earlyAbort=true")
                        && nf2.contains("muxStarted=true"), nf2);

        // ---- v1.4.0 custom dimensions (720p / 854w / exact)
        int[] d1 = CustomPreset.parseDimension("720p");
        int[] d2 = CustomPreset.parseDimension("854x480");
        int[] d3 = CustomPreset.parseDimension("854w");
        int[] d4 = CustomPreset.parseDimension("1280");
        int[] d5 = CustomPreset.parseDimension("1280px");
        int[] d6 = CustomPreset.parseDimension(" 480H ");
        check("dimension parse forms",
                d1 != null && d1[0] == CustomPreset.DIM_HEIGHT && d1[1] == 720
                        && d2 != null && d2[0] == CustomPreset.DIM_EXACT && d2[2] == 854 && d2[3] == 480
                        && d3 != null && d3[0] == CustomPreset.DIM_WIDTH && d3[1] == 854
                        && d4 != null && d4[0] == CustomPreset.DIM_LONGEST && d4[1] == 1280
                        && d5 != null && d5[0] == CustomPreset.DIM_LONGEST && d5[1] == 1280
                        && d6 != null && d6[0] == CustomPreset.DIM_HEIGHT && d6[1] == 480
                        && CustomPreset.parseDimension("") == null
                        && CustomPreset.parseDimension(null) == null,
                "720p/854x480/854w/1280/1280px/480H");
        boolean dimThrew = false;
        try { CustomPreset.parseDimension("abc"); } catch (IllegalArgumentException expected) { dimThrew = true; }
        int[] dClamp = CustomPreset.parseDimension("999999p");
        check("dimension invalid throws + huge clamps",
                dimThrew && dClamp != null && dClamp[1] == CustomPreset.MAX_DIM, "abc throws, 999999p clamps");

        CustomPreset dimH = new CustomPreset("My480", 0, 0, CustomPreset.CODEC_AUTO, 0);
        dimH.applyDimension(CustomPreset.parseDimension("480p"));
        CompressPlanner.Plan dimPlan = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.CUSTOM, 50, 10, dimH);
        check("plan custom 480p height auto width",
                dimPlan.height == 480 && dimPlan.width == 854 && !dimPlan.exactDims,
                dimPlan.width + "x" + dimPlan.height);
        CustomPreset dimExact = new CustomPreset("Exact", 0, 0, CustomPreset.CODEC_AUTO, 0);
        dimExact.applyDimension(CustomPreset.parseDimension("640x360"));
        CompressPlanner.Plan exactPlan = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.CUSTOM, 50, 10, dimExact);
        check("plan custom exact dims",
                exactPlan.width == 640 && exactPlan.height == 360 && exactPlan.exactDims,
                exactPlan.width + "x" + exactPlan.height);
        int[] dimW = CustomPreset.fitDimsFor(CustomPreset.DIM_WIDTH, 1280, 0, 0, 640, 360);
        check("fitDims width never upscales", dimW[0] == 640 && dimW[1] == 360, dimW[0] + "x" + dimW[1]);

        // ---- v1.4.0 quality / CRF customization
        CustomPreset crfPreset = new CustomPreset("CRF23", 1280, 0, CustomPreset.CODEC_H264, 0);
        crfPreset.qualityMode = CustomPreset.QM_CQ;
        crfPreset.crf = 23;
        CompressPlanner.Plan crfPlan = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.CUSTOM, 50, 10, crfPreset);
        check("plan preset CRF -> CQ mode",
                crfPlan.bitrateMode == CompressPlanner.BR_CQ && crfPlan.crf == 23
                        && crfPlan.preferCq && !crfPlan.preferVbr
                        && crfPlan.summary.contains("CRF 23"),
                crfPlan.summary);
        CustomPreset cbrPreset = new CustomPreset("Fixed", 1280, 1500, CustomPreset.CODEC_H264, 30);
        cbrPreset.qualityMode = CustomPreset.QM_CBR;
        CompressPlanner.Plan cbrPlan = CompressPlanner.plan(p, big.length(), CompressPlanner.Mode.CUSTOM, 50, 10, cbrPreset);
        check("plan preset CBR mode",
                cbrPlan.bitrateMode == CompressPlanner.BR_CBR && !cbrPlan.preferVbr && !cbrPlan.preferCq
                        && cbrPlan.videoBitrate == 1_500_000,
                "mode=" + cbrPlan.bitrateMode + " br=" + cbrPlan.videoBitrate);
        CustomPreset legacy = new CustomPreset("Legacy", 1280, 1500, CustomPreset.CODEC_H264, 30);
        check("preset defaults are auto (back-compat)",
                legacy.crf == -1 && legacy.qualityMode == CustomPreset.QM_AUTO
                        && legacy.dimKind == CustomPreset.DIM_LONGEST && legacy.dimValue == 1280
                        && legacy.gopSeconds == 0 && legacy.audioBitrateKbps == 0,
                legacy.describe());

        // ---- v1.4.0 internal log ring buffer + file mirror
        AppLog.resetForTest();
        File logFile = new File(root, "smooth-log.txt");
        AppLog.init(logFile);
        for (int i = 0; i < AppLog.MAX_LINES + 5; i++) AppLog.i("Test", "line " + i);
        check("applog ring caps at max lines",
                AppLog.size() == AppLog.MAX_LINES && AppLog.dump().contains("line " + (AppLog.MAX_LINES + 4)),
                "size=" + AppLog.size());
        check("applog dump(last) tail",
                AppLog.dump(2).split("\n").length == 2 && AppLog.dump(2).contains("line " + (AppLog.MAX_LINES + 4)),
                "tail 2");
        check("applog file mirror written", logFile.isFile() && logFile.length() > 0, logFile.length() + " bytes");
        AppLog.clear();
        check("applog clear empties", AppLog.size() == 0 && AppLog.dump().isEmpty(), "size=" + AppLog.size());
        AppLog.resetForTest();

        // ---- v1.4.0 long ledger errors survive round-trip (diagnostics!)
        StringBuilder longErr = new StringBuilder("encoder produced no frames [c2.qti.avc.encoder ");
        for (int i = 0; i < 500; i++) longErr.append('x');
        longErr.append(" fed=817 out=0]");
        File lf2 = new File(root, "ledger-long.txt");
        Ledger ledgerLong = new Ledger(lf2);
        Ledger.Entry le = new Ledger.Entry();
        le.status = Ledger.Status.FAILED;
        le.createdAt = 1_700_000_200_000L;
        le.origSize = 999;
        le.origPath = "/x.mp4"; le.name = "x.mp4"; le.error = longErr.toString();
        ledgerLong.add(le);
        Ledger re3 = new Ledger(lf2); re3.load();
        check("ledger long error round-trip",
                re3.entries().size() == 1 && re3.entries().get(0).error.equals(longErr.toString()),
                "len=" + (re3.entries().isEmpty() ? -1 : re3.entries().get(0).error.length()));

        // ---- v1.4.1 candidate de-duplication (overlapping watched folders)
        ScanEngine.Candidate dupA = new ScanEngine.Candidate();
        dupA.path = "/x/a.mp4"; dupA.size = 100; dupA.name = "a.mp4";
        ScanEngine.Candidate dupB = new ScanEngine.Candidate();
        dupB.path = "/x/a.mp4"; dupB.size = 100; dupB.name = "a.mp4";
        ScanEngine.Candidate dupC = new ScanEngine.Candidate();
        dupC.path = "/x/a.mp4"; dupC.size = 200; dupC.name = "a.mp4";
        java.util.List<ScanEngine.Candidate> deduped = ScanEngine.dedupeCandidates(
                java.util.Arrays.asList(dupA, dupB, dupC, dupA));
        check("dedupeCandidates keeps first per path+size",
                deduped.size() == 2 && deduped.get(0) == dupA && deduped.get(1) == dupC,
                "size=" + deduped.size());
        check("dedupeCandidates null/empty safe",
                ScanEngine.dedupeCandidates(null).isEmpty()
                        && ScanEngine.dedupeCandidates(new java.util.ArrayList<>()).isEmpty(),
                "empty");

        // ---- v1.4.1 learned encoder config (preferAttempt)
        EncoderDiagnostics.Attempt semiRich = new EncoderDiagnostics.Attempt(
                "video/hevc", EncoderDiagnostics.CF_SEMIPLANAR, false, false);
        check("attempt key format", semiRich.key().equals("video/hevc|21|0|0"), semiRich.key());
        java.util.List<EncoderDiagnostics.Attempt> learned = EncoderDiagnostics.preferAttempt(
                atts, "video/avc|21|0|0");
        check("preferAttempt moves learned config first",
                learned.size() == atts.size()
                        && learned.get(0).label().equals("semi-planar-byte/rich")
                        && learned.get(1).label().equals("flexible-image/rich"),
                learned.get(0).label());
        java.util.List<EncoderDiagnostics.Attempt> unlearned = EncoderDiagnostics.preferAttempt(
                atts, "video/avc|99|0|0");
        check("preferAttempt unknown key keeps order",
                unlearned.size() == atts.size()
                        && unlearned.get(0).label().equals("flexible-image/rich")
                        && EncoderDiagnostics.preferAttempt(null, "x").isEmpty(),
                "unchanged");

        // ---- v1.5.0 phone guard decisions (pure logic)
        PhoneGuard.Snapshot healthy = new PhoneGuard.Snapshot();
        healthy.batteryPct = 62; healthy.charging = false; healthy.plugged = false;
        healthy.tempX10 = 368; healthy.thermal = PhoneGuard.THERMAL_NONE;
        healthy.availMemBytes = 2_000_000_000L; healthy.totalMemBytes = 6_000_000_000L;
        healthy.processPssKb = 180 * 1024;
        check("phone guard healthy proceeds",
                PhoneGuard.pauseReason(healthy, true, false, 15) == null, "62% 36.8C NONE");
        PhoneGuard.Snapshot lowBatt = new PhoneGuard.Snapshot();
        lowBatt.batteryPct = 9; lowBatt.plugged = false; lowBatt.tempX10 = 350;
        lowBatt.thermal = PhoneGuard.THERMAL_NONE;
        String lowReason = PhoneGuard.pauseReason(lowBatt, true, false, 15);
        check("phone guard pauses low unplugged battery",
                lowReason != null && lowReason.contains("battery low"), String.valueOf(lowReason));
        lowBatt.plugged = true;
        check("phone guard charging low battery proceeds",
                PhoneGuard.pauseReason(lowBatt, true, false, 15) == null, "plugged");
        PhoneGuard.Snapshot hotBatt = new PhoneGuard.Snapshot();
        hotBatt.batteryPct = 80; hotBatt.plugged = true; hotBatt.tempX10 = 430;
        hotBatt.thermal = PhoneGuard.THERMAL_NONE;
        String hotReason = PhoneGuard.pauseReason(hotBatt, true, false, 15);
        check("phone guard pauses hot battery even charging",
                hotReason != null && hotReason.contains("hot"), String.valueOf(hotReason));
        PhoneGuard.Snapshot thermally = new PhoneGuard.Snapshot();
        thermally.batteryPct = 80; thermally.plugged = true; thermally.tempX10 = 360;
        thermally.thermal = PhoneGuard.THERMAL_SEVERE;
        check("phone guard pauses on thermal severe",
                PhoneGuard.pauseReason(thermally, true, false, 15) != null, "SEVERE");
        thermally.thermal = PhoneGuard.THERMAL_MODERATE;
        check("phone guard gentle pauses at moderate, normal does not",
                PhoneGuard.pauseReason(thermally, true, true, 15) != null
                        && PhoneGuard.pauseReason(thermally, true, false, 15) == null,
                "MODERATE gentle-only");
        check("phone guard off never pauses",
                PhoneGuard.pauseReason(lowBatt, false, false, 15) == null
                        && PhoneGuard.pauseReason(hotBatt, false, false, 15) == null
                        && PhoneGuard.pauseReason(thermally, false, true, 15) == null,
                "guard off");
        PhoneGuard.Snapshot cpuA = new PhoneGuard.Snapshot();
        cpuA.cpuTimeMs = 1000; cpuA.wallMs = 10_000;
        PhoneGuard.Snapshot cpuB = new PhoneGuard.Snapshot();
        cpuB.cpuTimeMs = 2500; cpuB.wallMs = 20_000;
        check("phone guard cpu percent between samples",
                PhoneGuard.cpuPercentBetween(cpuA, cpuB) == 15
                        && PhoneGuard.cpuPercentBetween(cpuB, cpuA) == -1
                        && PhoneGuard.cpuPercentBetween(null, cpuB) == -1,
                "1500ms cpu / 10000ms wall = 15%");
        check("phone guard labels and summary",
                PhoneGuard.thermalLabel(PhoneGuard.THERMAL_SEVERE).equals("SEVERE")
                        && PhoneGuard.healthLabel(2).equals("Good")
                        && PhoneGuard.tempLabel(368).equals("36.8°C")
                        && PhoneGuard.summary(healthy, 42).contains("cpu 42%")
                        && PhoneGuard.summary(healthy, 42).contains("batt 62%"),
                PhoneGuard.summary(healthy, 42));

        System.out.println("----");
        System.out.println("passed=" + passed + " failed=" + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void copy(File src, File dst) throws Exception {
        try (java.io.InputStream in = new java.io.FileInputStream(src);
             java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
