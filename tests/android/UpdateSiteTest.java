// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

public class UpdateSiteTest {
    public static void main(String[] args) {
        // The tag in the address a redirect gives.
        String page = "https://github.com/tiann/iDroid/releases/tag/";
        if (!"v0.9".equals(UpdateSite.tagOf(page + "v0.9"))) throw new AssertionError();
        if (!"v0.9".equals(UpdateSite.tagOf(page + "v0.9?foo=bar#x"))) throw new AssertionError();
        if (!"v0.9".equals(UpdateSite.tagOf("/tiann/iDroid/releases/tag/v0.9"))) throw new AssertionError();
        if (!"v0.10".equals(UpdateSite.tagOf(page + "v0.10/"))) throw new AssertionError();
        for (String none : new String[] {null, "", "https://github.com/tiann/iDroid/releases", page,
                "https://github.com/other/iDroid/releases/tag/v0.9", "https://github.com/tiann/iDroid/releases/latest"})
            if (UpdateSite.tagOf(none) != null) throw new AssertionError(none);

        // Versions as the API's tags and release names gave them.
        if (!"0.9".equals(UpdateSite.versionOfTag("v0.9")) || !"0.10".equals(UpdateSite.versionOfTag("V0.10"))
                || !"0.9".equals(UpdateSite.versionOfTag("0.9")) || UpdateSite.versionOfTag(null) != null)
            throw new AssertionError();
        if (!"0.9-86-gb8ea481".equals(UpdateSite.versionOfTitle("iDroid beta 0.9-86-gb8ea481"))
                || !"1.0".equals(UpdateSite.versionOfTitle("iDroid beta v1.0"))
                || !"".equals(UpdateSite.versionOfTitle(null)) || !"".equals(UpdateSite.versionOfTitle("  ")))
            throw new AssertionError();

        // Addresses by the workflow's naming, each an APK that can be asked for.
        String site = "https://github.com/tiann/iDroid/releases/";
        if (!UpdateSite.asset("v0.9").equals(site + "download/v0.9/iDroid-v0.9.apk"))
            throw new AssertionError(UpdateSite.asset("v0.9"));
        if (!UpdateSite.asset(UpdateSite.BETA_TAG).equals(site + "download/beta/iDroid-beta.apk"))
            throw new AssertionError(UpdateSite.asset(UpdateSite.BETA_TAG));
        if (!UpdateSite.asset("a/b").equals(site + "download/a/b/iDroid-a-b.apk")) throw new AssertionError();
        if (!UpdateSite.page("v0.9").equals(page + "v0.9") || !UpdateSite.isPage(page + "v0.9", "v0.9")
                || UpdateSite.isPage(page + "v0.9", "v0.8") || UpdateSite.isPage(null, "v0.9"))
            throw new AssertionError();
        if (!UpdateSite.latest().equals(site + "latest") || !UpdateSite.feed().equals("https://github.com/tiann/iDroid/releases.atom"))
            throw new AssertionError();
        System.out.println("UpdateSite OK");
    }
}
