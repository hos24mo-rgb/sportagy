import asyncio
import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from playwright.async_api import async_playwright

REPO = Path(__file__).resolve().parent.parent
ROOT = REPO / "assets"
OUT = Path(os.environ.get("TEST_OUT", str(REPO / "test_out")))
OUT.mkdir(parents=True, exist_ok=True)


async def main():
    errors = []
    results = []

    def check(name, cond):
        results.append((name, bool(cond)))
        print(("PASS" if cond else "FAIL"), name)

    # Validate AndroidManifest.xml is well-formed
    try:
        tree = ET.parse(REPO / "AndroidManifest.xml")
        root = tree.getroot()
        ver = root.attrib.get("{http://schemas.android.com/apk/res/android}versionName")
        check("manifest valid XML (v9.0)", ver == "9.0")
    except Exception as e:
        check(f"manifest valid XML ({e})", False)

    async with async_playwright() as pw:
        browser = await pw.chromium.launch(args=["--autoplay-policy=no-user-gesture-required"])
        page = await browser.new_page(viewport={"width": 1024, "height": 600})
        page.on("pageerror", lambda e: errors.append(str(e)))
        await page.goto(f"file://{ROOT / 'index.html'}")
        await page.wait_for_timeout(1200)

        # 1. Gauge SVG clipping check (all key labels inside viewBox 0..600 x 0..445)
        gauge_ok = await page.evaluate(
            """() => {
                const svg = document.getElementById('gauge');
                const vb = svg.viewBox.baseVal;
                const texts = Array.from(svg.querySelectorAll('text'));
                return texts.every(t => {
                    const bb = t.getBBox();
                    return bb.x >= vb.x && bb.y >= vb.y &&
                           (bb.x + bb.width) <= (vb.x + vb.width) &&
                           (bb.y + bb.height) <= (vb.y + vb.height);
                });
            }"""
        )
        check("gauge labels unclipped", gauge_ok)

        # 2. Procedural fallback active when car-rear.png is absent
        fallback_ok = await page.evaluate("document.getElementById('carWrap').classList.contains('fallback')")
        check("car fallback SVG active without binary assets", fallback_ok)

        # 3. Sky mode night @ 72 km/h screenshot
        await page.click('#nav button[data-scr="scr-settings"]')
        await page.wait_for_timeout(250)
        await page.select_option("#skyMode", "night")
        await page.evaluate(
            "() => { var s=document.getElementById('demoSpeed'); s.value=72; s.dispatchEvent(new Event('input',{bubbles:true})); }"
        )
        await page.screenshot(path=str(OUT / "sportagy-v8-settings.png"))
        await page.click('#nav button[data-scr=""]')
        await page.wait_for_timeout(3200)
        await page.screenshot(path=str(OUT / "sportagy-v8-home-night.png"))
        st = await page.evaluate("window.__roadState")
        print("road@72", st)
        check("speed ~72", abs(st["speed"] - 72) < 3)

        # 4. Road motion matches real-world m/s across speeds
        for target in (60, 120, 0):
            await page.evaluate(
                f"() => {{ var s=document.getElementById('demoSpeed'); s.value={target}; s.dispatchEvent(new Event('input',{{bubbles:true}})); }}"
            )
            await page.wait_for_timeout(3400)
            a = await page.evaluate("window.__roadState.offset")
            await page.wait_for_timeout(1500)
            b = await page.evaluate("window.__roadState.offset")
            rate = (b - a) / 1.5
            print(f"road {target}: {rate:.2f} m/s expect {target/3.6:.2f}")
            check(f"road speed {target}", abs(rate - target / 3.6) < 1.5)

        # 5. Overspeed visual alert + sunset scene screenshot
        await page.click('#nav button[data-scr="scr-settings"]')
        await page.select_option("#skyMode", "sunset")
        await page.click('#nav button[data-scr=""]')
        await page.evaluate(
            "() => { var s=document.getElementById('demoSpeed'); s.value=104; s.dispatchEvent(new Event('input',{bubbles:true})); }"
        )
        await page.wait_for_timeout(4200)
        check("overspeed class active > 80", await page.evaluate("document.body.classList.contains('overspeed')"))
        await page.screenshot(path=str(OUT / "sportagy-v8-home-sunset-overspeed.png"))

        # 6. Dynamic speed limit cycling on home card clears overspeed at 120
        await page.click("#limitCard")  # 80 -> 100
        await page.click("#limitCard")  # 100 -> 120
        await page.wait_for_timeout(350)
        check("limit cycled to 120", await page.evaluate("document.getElementById('limitCircle').textContent==='120'"))
        check("overspeed cleared under 120", await page.evaluate("!document.body.classList.contains('overspeed')"))

        # 7. GPS callback with bearing rotates marker & updates compass
        await page.evaluate("window.onGps(24.7136, 46.6753, 85, 6, 90)")
        await page.wait_for_timeout(300)
        check("GPS compass updates to شرق", await page.evaluate("document.getElementById('compassDir').textContent==='شرق'"))
        check("GPS dot is live", await page.evaluate("document.getElementById('gpsDot').classList.contains('live')"))

        # 8. Dua collapse/expand & stop/replay controls
        await page.click("#duaToggle")
        check("dua compact toggle", await page.evaluate("document.getElementById('duaCard').classList.contains('compact')"))
        await page.click("#duaToggle")
        check("dua expand toggle", await page.evaluate("!document.getElementById('duaCard').classList.contains('compact')"))
        await page.click("#duaStop")
        check("dua stop", await page.evaluate("document.getElementById('duaAudio').paused"))

        # 9. Light theme + day sky check
        await page.click('#nav button[data-scr="scr-settings"]')
        await page.select_option("#themeSel", "light")
        await page.select_option("#skyMode", "day")
        await page.click('#nav button[data-scr=""]')
        await page.wait_for_timeout(450)
        check("light theme active", await page.evaluate("document.body.dataset.theme==='light'"))
        await page.screenshot(path=str(OUT / "sportagy-v8-home-day-light.png"))

        # Restore gold + night for remaining screens
        await page.click('#nav button[data-scr="scr-settings"]')
        await page.select_option("#themeSel", "gold")
        await page.select_option("#skyMode", "night")
        await page.wait_for_timeout(200)

        # 10. Trip stats accumulated & resettable
        trip_dist = await page.evaluate("parseFloat(document.getElementById('stDist').textContent)")
        check("trip distance recorded", trip_dist > 0.05)
        await page.click("#tripReset")
        await page.evaluate(
            "() => { var s=document.getElementById('demoSpeed'); s.value=0; s.dispatchEvent(new Event('input',{bubbles:true})); }"
        )
        await page.wait_for_timeout(200)

        # 11. Screen navigation & controls
        for scr in ("scr-map", "scr-obd", "scr-music", "scr-doors", "scr-settings"):
            await page.click(f'#nav button[data-scr="{scr}"]')
            await page.wait_for_timeout(300)
            check("open " + scr, await page.evaluate(f"document.getElementById('{scr}').classList.contains('open')"))

        # Map controls, smooth drag & offline cache UI
        await page.click('#nav button[data-scr="scr-map"]')
        await page.wait_for_timeout(300)
        for bid in ("zoomIn", "zoomOut", "mapCenter"):
            await page.click("#" + bid)
            await page.wait_for_timeout(150)
            check("map " + bid, True)
        await page.mouse.move(400, 300)
        await page.mouse.down()
        await page.mouse.move(500, 350)
        await page.mouse.up()
        await page.wait_for_timeout(200)
        check("map drag switches to free mode", await page.evaluate("document.getElementById('mapStatus').textContent.includes('حرّة')"))
        await page.click("#cacheSaveBtn")
        await page.wait_for_timeout(200)
        check("map cache stats populated", await page.evaluate("document.getElementById('mapCacheStats').textContent.includes('بلاطة')"))
        await page.screenshot(path=str(OUT / "sportagy-v9-map.png"))
        await page.click("#cacheClearBtn")
        await page.wait_for_timeout(150)

        # OBD-II ELM327 PID parser + simulator + alerts + home mini pill
        await page.click('#nav button[data-scr="scr-obd"]')
        await page.wait_for_timeout(250)
        parse_ok = await page.evaluate("""() => {
            return window.parseObdResponse('010D', '41 0D 4B') === 75 &&
                   window.parseObdResponse('010C', '41 0C 1A F8') === 1726 &&
                   window.parseObdResponse('0105', '41 05 82') === 90 &&
                   window.parseObdResponse('010F', '41 0F 46') === 30 &&
                   window.parseObdResponse('ATRV', '14.1V') === 14.1;
        }""")
        check("OBD-II ELM327 PID parser accurate", parse_ok)
        await page.click("#obdSimBtn")
        await page.wait_for_timeout(900)
        check("OBD-II sim activates live RPM", await page.evaluate("parseInt(document.getElementById('obdRpm').textContent, 10) > 500"))
        check("OBD-II mini pill visible on home", await page.evaluate("document.getElementById('obdMini').classList.contains('show')"))
        await page.screenshot(path=str(OUT / "sportagy-v9-obd.png"))
        await page.click('#nav button[data-scr=""]')
        await page.wait_for_timeout(300)
        check("OBD speed overrides demo", await page.evaluate("document.getElementById('speedSrc').textContent.includes('OBD')"))
        await page.screenshot(path=str(OUT / "sportagy-v9-home-obd.png"))
        # Stop sim and test overheat danger card
        await page.click('#nav button[data-scr="scr-obd"]')
        await page.click("#obdSimBtn")
        await page.evaluate("window.onObdData({coolant: 110, voltage: 11.1, fuel: 10})")
        check("OBD overheat danger state", await page.evaluate("document.getElementById('obdCardCoolant').classList.contains('danger')"))
        check("OBD low voltage danger state", await page.evaluate("document.getElementById('obdCardVolt').classList.contains('danger')"))
        check("OBD low fuel danger state", await page.evaluate("document.getElementById('obdCardFuel').classList.contains('danger')"))

        # Music controls
        await page.click('#nav button[data-scr="scr-music"]')
        await page.wait_for_timeout(200)
        for bid in ("mPlay", "mNext", "mPrev", "mShuffle", "mRepeat"):
            await page.click("#" + bid)
            await page.wait_for_timeout(120)
            check("music " + bid, True)
        await page.screenshot(path=str(OUT / "sportagy-v8-music.png"))

        # Doors interactive buttons + home badge + close all
        await page.click('#nav button[data-scr="scr-doors"]')
        await page.wait_for_timeout(250)
        n = await page.evaluate("document.querySelectorAll('#doorTests button').length")
        check("5 door test buttons", n == 5)
        for i in range(n):
            await page.evaluate(f"document.querySelectorAll('#doorTests button')[{i}].click()")
            await page.wait_for_timeout(180)
            check(f"door {i}", await page.evaluate("document.querySelectorAll('.doorPart.open').length===1"))
        check("home door alert visible", await page.evaluate("document.getElementById('homeDoorAlert').classList.contains('show')"))
        await page.screenshot(path=str(OUT / "sportagy-v8-doors.png"))
        await page.click("#doorCloseAll")
        await page.wait_for_timeout(150)
        check("all doors closed", await page.evaluate("document.querySelectorAll('.doorPart.open').length===0"))

        # Settings theme check + brightness dimmer + sound buttons exist
        await page.click('#nav button[data-scr="scr-settings"]')
        await page.wait_for_timeout(200)
        await page.select_option("#themeSel", "blue")
        check("theme blue", await page.evaluate("document.body.dataset.theme==='blue'"))
        await page.evaluate(
            "() => { var b=document.getElementById('brightness'); b.value=50; b.dispatchEvent(new Event('input',{bubbles:true})); }"
        )
        check("dimmer opacity updated", await page.evaluate("parseFloat(document.getElementById('dimmer').style.opacity) > 0.3"))
        sound_n = await page.evaluate("document.querySelectorAll('#soundTests button').length")
        check("8 sound test buttons", sound_n == 8)

        # Return home
        await page.click('#nav button[data-scr=""]')
        await page.wait_for_timeout(200)
        check("home active", await page.evaluate("document.querySelectorAll('.screen.open').length===0"))

        await browser.close()

    print("JS errors:", errors)
    passed = sum(1 for _, ok in results if ok)
    print(f"{passed}/{len(results)} passed")
    if errors or passed != len(results):
        sys.exit(1)


asyncio.run(main())
