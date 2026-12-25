// Walks the OfferMate demo on an iPhone simulator as a person would (what ci/offermate-apk-walk.py does on Android): it
// finds things by what VoiceOver would say, taps them and keeps a screenshot of each step.
import XCTest

final class Walk: XCTestCase {
    private let app = XCUIApplication(bundleIdentifier: "com.kaveq.offermate.demo")
    private var step = 0

    private func snap(_ name: String) {
        step += 1
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        shot.name = String(format: "%02d-%@", step, name)
        shot.lifetime = .keepAlways
        add(shot)
    }

    @discardableResult
    private func find(_ text: String, seconds: TimeInterval = 30, _ line: UInt = #line) -> XCUIElement {
        let e = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS[c] %@ AND elementType != %d", text, XCUIElement.ElementType.application.rawValue)).firstMatch
        if !e.waitForExistence(timeout: seconds) {
            snap("missing")
            XCTFail("not on the screen: \(text)\n\(app.debugDescription.prefix(6_000))", line: line)
        }
        return e
    }

    private func tap(_ button: String, _ line: UInt = #line) {
        let b = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] %@", button)).firstMatch
        if !b.waitForExistence(timeout: 30) {
            snap("missing")
            XCTFail("no button: \(button)\n\(app.debugDescription.prefix(6_000))", line: line)
        }
        b.tap()
    }

    private func write(_ text: String, in label: String, _ line: UInt = #line) {
        let field = app.webViews.textFields.matching(NSPredicate(format: "label CONTAINS[c] %@", label)).firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 30), "no field to write in: \(label)", line: line)
        // a slow simulator can lose the tap, and then the text goes nowhere: look, and do it again as a person would
        // (an empty field gives its placeholder as its value)
        for _ in 1...4 where field.value as? String != text {
            field.tap()
            sleep(1)
            if let left = field.value as? String, !left.isEmpty, left != field.placeholderValue {
                field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: left.count))
            }
            field.typeText(text)
            sleep(1)
        }
        XCTAssertEqual(field.value as? String, text, "the text did not arrive in: \(label)", line: line)
        // the keyboard can cover the button that comes next: put it away, as a person would
        let done = app.toolbars.buttons["Done"].firstMatch
        if done.exists {
            done.tap()
            sleep(1)
        }
    }

    func testTheDemo() {
        continueAfterFailure = false
        app.launch()
        find("Continue with mobile", seconds: 120)
        sleep(10)
        snap("welcome")
        // the simulator can take some seconds to paint a page that already answers to VoiceOver; a tap before that is lost
        for _ in 1...6 where !app.webViews.textFields.firstMatch.exists {
            tap("Continue with mobile")
            _ = app.webViews.textFields.firstMatch.waitForExistence(timeout: 8)
        }
        write("9876543210", in: "Mobile number")
        snap("phone")
        tap("Send code")
        write("123456", in: "6-digit code")
        tap("Verify and continue")
        write("Asha Rao", in: "Your name")
        tap("Get started")
        find("Your budget")
        snap("budget")
        tap("Close")
        find("Your AI agents")
        snap("agents")
        tap("Stores")
        snap("stores")
        tap("Flipkart")
        snap("store")
        tap("Shop on Flipkart")
        // the store inside the app, whatever the store's own page says to a simulator in a data centre
        find("Your agents are with you")
        sleep(8)
        snap("inside-a-store")
        tap("Close the store")
        find("Shop on Flipkart")
        snap("back-in-the-app")
        XCTAssertEqual(app.state, .runningForeground)

        // closed and opened again, it is still signed in
        app.terminate()
        app.launch()
        find("Your AI agents", seconds: 60)
        sleep(2)   // the text can be found before its first frame is drawn
        snap("opened-again")
    }
}
