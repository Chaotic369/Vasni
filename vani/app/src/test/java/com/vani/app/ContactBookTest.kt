package com.vani.app

import com.vani.app.assistant.BookContact
import com.vani.app.assistant.ContactBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContactBookTest {
    @Test fun bulkParsesNumbersAndExtras() {
        val l = ContactBook.parseBulk("Mom=9876543210|Dad=+911234567890,wa=+919811111111,tg=+919822222222\nbad row")
        assertEquals(2, l.size)
        assertEquals("Mom", l[0].name)
        assertEquals("9876543210", l[0].number)
        assertEquals("+919811111111", l[1].whatsapp)
        assertEquals("+919822222222", l[1].telegram)
    }

    @Test fun bulkSkipsRowsWithoutNumber() {
        assertEquals(0, ContactBook.parseBulk("Mom=;=123;nothing").size)
    }

    @Test fun waDigitsAddsCountryCodeToBareNumbers() {
        assertEquals("919876543210", ContactBook.waDigits(BookContact("A", "9876543210")))
        assertEquals("19876543210", ContactBook.waDigits(BookContact("A", "9876543210"), "1"))
        assertEquals("441234567890", ContactBook.waDigits(BookContact("A", "+441234567890")))
        assertNull(ContactBook.waDigits(BookContact("A", "123")))
    }

    @Test fun separateWhatsappAndTelegramNumbersWin() {
        val b = BookContact("A", "9876543210", whatsapp = "+919811111111", telegram = "+919822222222")
        assertEquals("919811111111", ContactBook.waDigits(b))
        assertEquals("919822222222", ContactBook.tgDigits(b))
    }
}
