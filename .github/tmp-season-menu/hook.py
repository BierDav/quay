"""Lets the runner see the test's scene and its last keys."""
p = "client/ui/shared/src/jvmTest/kotlin/quay/ui/shared/TvAppTest.kt"
s = open(p).read()
def r(o, n):
    global s
    assert s.count(o) == 1, o
    s = s.replace(o, n)
r("            val library = OfflineFirstLibraryRepository(store.session.database)\n",
  "            System.getProperties()[\"quay.test\"] = this\n            System.getProperties()[\"quay.step\"] = \"\"\n"
  "            val library = OfflineFirstLibraryRepository(store.session.database)\n")
step = '        System.getProperties()["quay.step"] = "${System.getProperties()["quay.step"]} | %s"\n'
r("    internal fun ComposeUiTest.press(key: Key) {\n", "    internal fun ComposeUiTest.press(key: Key) {\n" + step % "${focusedLabel()} @${mainClock.currentTime}/${System.currentTimeMillis() % 1000000} $key")
r("    internal fun ComposeUiTest.back() {\n", "    internal fun ComposeUiTest.back() {\n" + step % "back @${mainClock.currentTime}/${System.currentTimeMillis() % 1000000}")
open(p, "w").write(s)

import shutil
shutil.copy(".github/tmp-season-menu/TvCostProbe.kt", "client/ui/shared/src/jvmTest/kotlin/quay/ui/shared/TvCostProbe.kt")
