package il.booksvoice.reader

import org.junit.Test

/** Not a test: fills the library before the car emulator's own media screen is opened. */
class CarSeed {
    @Test fun seed() {
        Store.init(Kit.inst.targetContext)
        Kit.book("a.epub|1", "מבוא לניצחון"); Kit.book("b.epub|2", "הים השקט"); Kit.book("c.epub|3", "סיפורים קצרים לפני השינה")
        Store.savePos("b.epub|2", 1, 4); Store.savePos("a.epub|1", 3, 5)
        Store.addHist("a.epub|1", 1, 9, 0, "sleep"); Store.addMark("a.epub|1", 5, 2, Kit.lines[1]); Store.voice = Kit.VOICE
    }
}
