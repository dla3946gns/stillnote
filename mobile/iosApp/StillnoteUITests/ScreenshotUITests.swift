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


        // Keep this in the existing CI-selected journey, so both appearances
        // exercise the new feature without a separate simulator build.
        tapTab("홈")
        let weekly = app.buttons["weekly-tasks-open"]
        let weeklyCreate = app.buttons["weekly-tasks-create"]
        let token = String(UUID().uuidString.prefix(8))
        let sourceTitle = "Weekly source \(token)"
        let chosen = "Plan \(token)"
        let other = "Read \(token)"
        let completed = "Done \(token)"
        let originalBody = "\(chosen)\n\(other)\n- [x] \(completed)"
        let markedBody = "- [ ] \(chosen)\n- [ ] \(other)\n- [x] \(completed)"
        require(create, "Weekly source create")
        create.tap()
        require(titleField, "Weekly source title")
        titleField.tap()
        titleField.typeText(sourceTitle)
        require(bodyField, "Weekly source body")
        bodyField.tap()
        bodyField.typeText(originalBody)
        require(save, "Save weekly source")
        save.tap()

        let source = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", sourceTitle)).firstMatch
        require(source, "Weekly source saved")
        source.tap()
        let menu = app.buttons["메모 작업"]
        require(menu, "Weekly editor menu")
        menu.tap()
        let mark = app.buttons["본문을 할 일로 표시"]
        require(mark, "Mark body as tasks")
        mark.tap()
        require(bodyField, "Marked body")
        XCTAssertEqual(bodyField.value as? String, markedBody)
        require(save, "Save marked source")
        save.tap()

        func selectWeeklyTask() {
            require(weekly, "Open weekly tasks")
            weekly.tap()
            require(weeklyCreate, "Weekly create disabled", matching: "exists == true")
            XCTAssertFalse(weeklyCreate.isEnabled)
            // The underlying home note row includes its entire body preview in
            // its accessibility label. Match task-row labels exactly so that a
            // completed line in the source note cannot satisfy the sheet query.
            let selected = app.buttons.matching(NSPredicate(format: "label == %@", chosen)).firstMatch
            let unselected = app.buttons.matching(NSPredicate(format: "label == %@", other)).firstMatch
            require(selected, "Selectable weekly task")
            require(unselected, "Unselected weekly task")
            let completedTask = app.buttons.matching(NSPredicate(format: "label == %@", completed)).firstMatch
            XCTAssertFalse(completedTask.exists, "Completed task must not appear as a selectable row")
            selected.tap()
            require(weeklyCreate, "Create selected weekly task")
            weeklyCreate.tap()
            require(titleField, "Weekly draft title")
            XCTAssertEqual(titleField.value as? String, "이번 주 할 일")
            require(bodyField, "Weekly draft body")
            XCTAssertEqual(bodyField.value as? String, "- [ ] \(chosen)")
        }

        selectWeeklyTask()
        let cancel = app.buttons["취소"]
        require(cancel, "Cancel weekly draft")
        cancel.tap()
        require(source, "Source preserved after cancellation")
        selectWeeklyTask()
        require(save, "Save weekly draft")
        save.tap()
        require(source, "Source preserved after saving weekly draft")
        source.tap()
        require(bodyField, "Original marked source after draft save")
        XCTAssertEqual(bodyField.value as? String, markedBody)
    }
}
