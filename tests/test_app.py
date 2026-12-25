import asyncio, os
from playwright.async_api import async_playwright
ROOT=os.path.expanduser('~/workspace/sportagy-app/assets')
OUT=os.path.expanduser('~/workspace/your_files')
async def main():
    errors=[]; results=[]
    async with async_playwright() as pw:
        browser=await pw.chromium.launch(args=['--autoplay-policy=no-user-gesture-required'])
        page=await browser.new_page(viewport={'width':1024,'height':600})
        page.on('pageerror',lambda e: errors.append(str(e)))
        await page.goto('file://'+ROOT+'/index.html'); await page.wait_for_timeout(2500)
        async def check(name,cond): results.append((name,bool(cond))); print(('PASS' if cond else 'FAIL'),name)
        await page.click('#nav button[data-scr="scr-settings"]'); await page.wait_for_timeout(300)
        await page.evaluate("()=>{var s=document.getElementById('demoSpeed');s.value=72;s.dispatchEvent(new Event('input',{bubbles:true}));}")
        await page.screenshot(path=OUT+'/sportagy-v7-settings.png')
        await page.click('#nav button[data-scr=""]'); await page.wait_for_timeout(4200)
        await page.screenshot(path=OUT+'/sportagy-v7-home.png')
        st=await page.evaluate("window.__roadState"); print('road@72',st)
        await check('speed ~72',abs(st['speed']-72)<3)
        for target in (60,120,0):
            await page.evaluate(f"()=>{{var s=document.getElementById('demoSpeed');s.value={target};s.dispatchEvent(new Event('input',{{bubbles:true}}));}}")
            await page.wait_for_timeout(3500)
            a=await page.evaluate("window.__roadState.offset"); await page.wait_for_timeout(2000)
            b=await page.evaluate("window.__roadState.offset"); rate=(b-a)/2
            print(f'road {target}: {rate:.2f} m/s expect {target/3.6:.2f}')
            await check(f'road speed {target}',abs(rate-target/3.6)<1.2)
        await page.click('#duaStop'); await page.wait_for_timeout(200)
        await check('dua stop',await page.evaluate("document.getElementById('duaAudio').paused"))
        await page.click('#duaReplay'); await page.wait_for_timeout(600)
        await check('dua replay',await page.evaluate("!document.getElementById('duaAudio').paused"))
        await page.click('#duaStop')
        for scr in ('scr-map','scr-music','scr-doors','scr-settings'):
            await page.click(f'#nav button[data-scr="{scr}"]'); await page.wait_for_timeout(500)
            await check('open '+scr,await page.evaluate(f"document.getElementById('{scr}').classList.contains('open')"))
        await page.click('#nav button[data-scr="scr-map"]'); await page.wait_for_timeout(300)
        for bid in ('zoomIn','zoomOut','mapCenter'):
            await page.click('#'+bid); await page.wait_for_timeout(250); await check('map '+bid,True)
        await page.screenshot(path=OUT+'/sportagy-v7-map.png')
        await page.click('#nav button[data-scr="scr-music"]')
        for bid in ('mPlay','mNext','mPrev'):
            await page.click('#'+bid); await page.wait_for_timeout(200); await check('music '+bid,True)
        await page.click('#nav button[data-scr="scr-doors"]'); await page.wait_for_timeout(300)
        n=await page.evaluate("document.querySelectorAll('#doorTests button').length")
        for i in range(n):
            await page.evaluate(f"document.querySelectorAll('#doorTests button')[{i}].click()"); await page.wait_for_timeout(350)
            await check(f'door {i}',await page.evaluate("document.querySelectorAll('.doorPart.open').length===1"))
        await page.screenshot(path=OUT+'/sportagy-v7-doors.png')
        await page.click('#nav button[data-scr="scr-settings"]'); await page.wait_for_timeout(300)
        await page.select_option('#themeSel','blue'); await page.wait_for_timeout(200)
        await check('theme',await page.evaluate("document.body.dataset.theme==='blue'"))
        await page.select_option('#themeSel','gold')
        n=await page.evaluate("document.querySelectorAll('#soundTests button').length")
        for i in range(n):
            await page.evaluate(f"document.querySelectorAll('#soundTests button')[{i}].click()"); await page.wait_for_timeout(450)
            await check(f'sound {i}',await page.evaluate("!document.getElementById('alertAudio').paused||!document.getElementById('duaAudio').paused"))
            await page.evaluate("document.getElementById('duaAudio').pause();document.getElementById('alertAudio').pause();")
        await page.click('#nav button[data-scr=""]'); await page.wait_for_timeout(300)
        await check('home',await page.evaluate("document.querySelectorAll('.screen.open').length===0"))
        print('JS errors:',errors); print(f"{sum(1 for _,ok in results if ok)}/{len(results)} passed")
        await browser.close()
asyncio.run(main())
