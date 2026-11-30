import XCTest

final class ScreenshotUITests: XCTestCase {
    @MainActor
    func testCaptureHomeSearchSettingsAndEditor() throws {
        continueAfterFailure = false
        let app = XCUIApplication(bundleIdentifier: "com.stillnotes.app")
        app.launch()

        let title = "AJ Notes UI QA"
        let body = "A synthetic note for screenshot comparison."
        func require(_ element: XCUIElement, _ name: String, matching condition: String = "hittable == true",
                     file: StaticString = #filePath, line: UInt = #line) {
            let ready = XCTNSPredicateExpectation(predicate: NSPredicate(format: condition), object: element)
            guard XCTWaiter.wait(for: [ready], timeout: 15) == .completed else {
                let hierarchy = XCTAttachment(string: app.debugDescription)
                hierarchy.name = "accessibility-hierarchy-\(name)"
                hierarchy.lifetime = .keepAlways
                add(hierarchy)
                capture("failure-\(name)")
                XCTFail("Timed out waiting for \(name) (\(condition))", file: file, line: line)
                return
            }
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
        func tapTab(_ name: String) {
            let button = tab(name)
            XCTAssertTrue(button.waitForExistence(timeout: 15), "Missing tab: \(name)")
            button.tap()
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
        if statusDismiss.exists {
            statusDismiss.tap()
            require(statusDismiss, "Saved status dismissed", matching: "exists == false")
        }
        tapTab("검색")
        let search = app.textFields["notes-search-field"]
        require(search, "Search field")
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForExistence(timeout: 15), "Search keyboard did not open on entry")
        search.typeText("UI QA")
        XCTAssertEqual(search.value as? String, "UI QA")
        require(note, "Matching search result")
        require(homeTab, "Home tab hidden during search input", matching: "hittable == false")
        capture("search")
        search.typeText("\n")
        require(keyboard, "Search keyboard dismissed", matching: "exists == false")
        let searchTab = tab("검색")
        require(searchTab, "Search tab restored after submit")
        XCTAssertTrue(searchTab.isSelected)
        tapTab("설정")
        require(app.buttons["백업 가져오기"], "Import backup")
        XCTAssertTrue(tab("설정").isSelected)
        capture("settings")
    }
}
