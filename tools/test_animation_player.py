"""Run with Playwright and an exported HTML path. No network or QuPath required."""
from pathlib import Path
import argparse
from playwright.sync_api import sync_playwright


def verify(player, browser):
    page = browser.new_page(offline=True)
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(player.resolve().as_uri())
    # The first repaint can have an earlier timestamp than the click handler.
    page.evaluate("""() => {
        const raf = window.requestAnimationFrame.bind(window);
        let first = true;
        window.requestAnimationFrame = fn => raf(t => {
            if (first) { first = false; fn(t - 120); }
            else fn(t);
        });
        document.querySelector('#play').click();
    }""")
    for _ in range(50):
        page.wait_for_timeout(40)
        if page.evaluate("at > 0.1"):
            break
    assert page.evaluate("index === 0 && playing && at > 0"), errors
    page.keyboard.press("Space")
    time = page.evaluate("at")
    page.wait_for_timeout(150)
    assert page.evaluate("at") == time
    if page.evaluate("!!D.cohort"):
        page.evaluate("window.originalInput=activeInput;window.fixedResults=scenes.filter(s=>s.shared)")
        for key in [*page.evaluate("Object.keys(D.wellReplays)"), page.evaluate("D.cohort.focus")]:
            page.locator(f'.members [data-key="{key}"]').click()
            for _ in range(125):
                page.wait_for_timeout(40)
                if page.evaluate("playing && !!scenes[index].series"):
                    break
            assert page.evaluate("playing && activeKey") == key, errors
            assert page.evaluate("fixedResults.every(s=>scenes.includes(s))")
            page.click("#returnImages")
            assert page.evaluate("scenes[index].type") == "groups"
        assert page.evaluate("activeInput === originalInput")
    if page.evaluate("!!D.plate"):
        assert page.locator("#plateGrid img").count() == page.evaluate("D.plate.acquired - D.plate.missing")
        page.keyboard.press("ArrowRight")
        assert page.evaluate("scenes[index].type") == "template"
        assert page.locator("#plateGrid .focus").count() == 1
        page.keyboard.press("ArrowRight")
        assert page.evaluate("scenes[index].type") == "image"
        page.click("#returnPlate")
        original = page.evaluate("D.plate.focus")
        page.evaluate("window.resultsBefore = scenes.filter(s => s.shared)")
        for key in [*page.evaluate("Object.keys(D.wellReplays)"), original]:
            well = key.split("/")[0]
            page.locator(f'[data-well="{well}"]').click()
            if page.locator("#fieldPicker").is_visible():
                assert page.evaluate("""Array.from(document.querySelectorAll('.fieldChoice')).every(b=>
                    b.lastElementChild.getBoundingClientRect().bottom<=b.getBoundingClientRect().bottom+1)""")
                page.locator(f'[data-key="{key}"]').click()
            for _ in range(100):
                page.wait_for_timeout(40)
                if page.evaluate("playing && scenes[index].series !== undefined"):
                    break
            assert page.evaluate("playing && activeWell") == well, errors
            assert page.evaluate("activeKey") == key, errors
            assert page.evaluate("resultsBefore.every(s => scenes.includes(s))")
            page.click("#returnPlate")
            assert page.locator("#plateGrid .focus").get_attribute("data-well") == well
    for i, types in enumerate(page.evaluate("scenes.map(s=>[s.type,!!s.drift,!!s.signals,!!s.before])")):
        kind, drift, signals, before = types
        page.evaluate("i=>{jump(i);at+=scenes[i].duration*.7;render()}", i)
        if kind == "join":
            assert page.locator(".branches button").count() >= 2
        if kind == "chart":
            assert page.locator("#explore svg, #explore .matrix, #explore .barList").count()
        if before:
            page.click("#split")
            assert page.locator("#splitRange").is_visible()
        if drift or signals:
            assert page.locator("#extra svg").count() == 1
    page.evaluate("at=total;render();pause()")
    page.click("#play")
    page.wait_for_timeout(550)
    assert page.evaluate("index === 0 && playing && at > 0"), errors
    assert not errors, errors
    page.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("html", type=Path, nargs="+")
    parser.add_argument("--browser", help="Optional path to a Chromium browser")
    args = parser.parse_args()
    with sync_playwright() as pw:
        browser = pw.chromium.launch(headless=True, executable_path=args.browser)
        for player in args.html:
            verify(player, browser)
            print("Passed", player.name)
        browser.close()
