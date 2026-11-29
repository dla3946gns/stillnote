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
            XCTAssertTrue(element.waitForExistence(timeout: 15), "Missing: \(name)")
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

        let searchTab = tab("검색")
        require(searchTab, "Search tab")
        searchTab.tap()
        let search = app.textFields["메모 검색"]
        require(search, "Search field")
        search.tap()
        search.typeText("UI QA")
        XCTAssertEqual(search.value as? String, "UI QA")
        require(note, "Matching search result")
        capture("search")
        search.typeText("\n")
        let settings = tab("설정")
        require(settings, "Settings tab")
        settings.tap()
        require(app.buttons["백업 가져오기"], "Import backup")
        capture("settings")
    }
}
