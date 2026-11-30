import XCTest

final class ScreenshotUITests: XCTestCase {
    @MainActor
    func testCaptureHomeSearchSettingsAndEditor() throws {
        continueAfterFailure = false
        let app = XCUIApplication(bundleIdentifier: "com.stillnotes.app")
        app.launch()

        let title = "AJ Notes UI QA"
        let body = "A synthetic note for screenshot comparison."
        func require(_ element: XCUIElement, _ name: String) {
            guard element.waitForExistence(timeout: 15) else {
                let hierarchy = XCTAttachment(string: app.debugDescription)
                hierarchy.name = "accessibility-hierarchy-\(name)"
                hierarchy.lifetime = .keepAlways
                add(hierarchy)
                XCTFail("Missing: \(name)")
                return
            }
            let ready = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hittable == true"), object: element)
            XCTAssertEqual(XCTWaiter.wait(for: [ready], timeout: 10), .completed, "Not visible: \(name)")
        }
        func capture(_ name: String) {
            let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        func tab(_ name: String) -> XCUIElement {
            app.tabBars.buttons[name]
        }
        func selectTab(_ name: String) {
            let button = tab(name)
            require(button, "\(name) tab")
            button.tap()
            let selected = XCTNSPredicateExpectation(predicate: NSPredicate(format: "selected == true"), object: button)
            XCTAssertEqual(XCTWaiter.wait(for: [selected], timeout: 10), .completed,
                           "Tab did not become selected: \(name)")
        }
        let create = app.buttons["새 메모"]
        require(create, "Create note")
        create.tap()
        let titleField = app.textFields["메모 제목"]
        require(titleField, "Editor title")
        titleField.tap()
        titleField.typeText(title)
        let bodyField = app.textViews["메모 내용"]
        require(bodyField, "Editor body")
        bodyField.tap()
        bodyField.typeText(body)
        let save = app.buttons["저장"]
        require(save, "Save")
        save.tap()
        let note = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", title)).firstMatch
        require(note, "Saved note")
        let homeTab = tab("홈")
        require(homeTab, "Home tab after save")
        let statusDismiss = app.buttons["닫기"]
        require(statusDismiss, "Saved status dismiss")
        XCTAssertFalse(statusDismiss.frame.intersects(app.tabBars.firstMatch.frame), "Status action overlaps tab bar")
        capture("home")
        note.tap()
        require(titleField, "Saved editor")
        XCTAssertEqual(titleField.value as? String, title)
        require(bodyField, "Saved body")
        XCTAssertEqual(bodyField.value as? String, body)
        capture("editor")
        let list = app.buttons["목록"]
        require(list, "Back to list")
        list.tap()

        require(note, "Returned to home")
        let dismiss = app.buttons["닫기"]
        if dismiss.exists && dismiss.isHittable { dismiss.tap() }
        selectTab("검색")
        let search = app.textFields["notes-search-field"]
        require(search, "Search field")
        search.tap()
        search.typeText("UI QA")
        XCTAssertEqual(search.value as? String, "UI QA")
        require(note, "Matching search result")
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 10))
        let hiddenTab = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hittable == false"), object: tab("홈"))
        XCTAssertEqual(XCTWaiter.wait(for: [hiddenTab], timeout: 10), .completed, "Tab bar remains interactive during keyboard input")
        capture("search")
        search.typeText("\n")
        selectTab("설정")
        require(app.buttons["백업 가져오기"], "Import backup")
        capture("settings")
    }
}
