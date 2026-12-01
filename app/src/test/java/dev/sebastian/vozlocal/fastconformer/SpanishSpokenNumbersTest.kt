package dev.sebastian.vozlocal.fastconformer

import org.junit.Assert.assertEquals
import org.junit.Test

class SpanishSpokenNumbersTest {

    @Test
    fun cardinalsAndGroupings() {
        assertEquals("25", SpanishSpokenNumbers.normalize("veinticinco"))
        assertEquals("134", SpanishSpokenNumbers.normalize("ciento treinta y cuatro"))
        assertEquals("2026", SpanishSpokenNumbers.normalize("dos mil veintiséis"))
        assertEquals("15,000", SpanishSpokenNumbers.normalize("quince mil"))
        assertEquals("2 millones", SpanishSpokenNumbers.normalize("dos millones"))
        assertEquals("120,000", SpanishSpokenNumbers.normalize("ciento veinte mil"))
        assertEquals("1000 pesos", SpanishSpokenNumbers.normalize("mil pesos")
            .replace("$1000", "1000 pesos")) // sanity check currency overrides raw cardinal
        assertEquals("$1000", SpanishSpokenNumbers.normalize("mil pesos"))
    }

    @Test
    fun decimalsAndPercentages() {
        assertEquals("3.5", SpanishSpokenNumbers.normalize("tres punto cinco"))
        assertEquals("0.25", SpanishSpokenNumbers.normalize("cero coma veinticinco"))
        assertEquals("1.2 millones", SpanishSpokenNumbers.normalize("uno punto dos millones"))
        assertEquals("versión 3.1.4", SpanishSpokenNumbers.normalize("versión tres punto uno punto cuatro"))
        assertEquals("20%", SpanishSpokenNumbers.normalize("veinte por ciento"))
        assertEquals("3.5%", SpanishSpokenNumbers.normalize("tres punto cinco por ciento"))
    }

    @Test
    fun currencyConversions() {
        assertEquals("$50", SpanishSpokenNumbers.normalize("cincuenta dólares"))
        assertEquals("$15.40", SpanishSpokenNumbers.normalize("quince dólares con cuarenta centavos"))
        assertEquals("$100", SpanishSpokenNumbers.normalize("cien pesos"))
        assertEquals("€20", SpanishSpokenNumbers.normalize("veinte euros"))
        assertEquals("€12.05", SpanishSpokenNumbers.normalize("doce euros con cinco céntimos"))
    }

    @Test
    fun clockTimesAndDates() {
        assertEquals("nos vemos a las 3:30", SpanishSpokenNumbers.normalize("nos vemos a las tres y media"))
        assertEquals("son las 7:15", SpanishSpokenNumbers.normalize("son las siete y cuarto"))
        assertEquals("el vuelo sale a las 7:15 pm", SpanishSpokenNumbers.normalize("el vuelo sale a las siete quince pm"))
        assertEquals("llega a las 7:05 de la tarde", SpanishSpokenNumbers.normalize("llega a las siete cero cinco de la tarde"))
        assertEquals("el 15 de marzo", SpanishSpokenNumbers.normalize("el quince de marzo"))
        assertEquals("el 1 de mayo de 2026", SpanishSpokenNumbers.normalize("el primero de mayo de dos mil veintiséis"))
    }

    @Test
    fun unitsVsProseAndNegatives() {
        assertEquals("corrí 5 kilómetros", SpanishSpokenNumbers.normalize("corrí cinco kilómetros"))
        assertEquals("falta 1 kilómetro", SpanishSpokenNumbers.normalize("falta un kilómetro"))
        assertEquals("vino un amigo a una casa", SpanishSpokenNumbers.normalize("vino un amigo a una casa"))
        assertEquals("diez menos cinco", SpanishSpokenNumbers.normalize("diez menos cinco"))
        assertEquals("la temperatura es -5 grados", SpanishSpokenNumbers.normalize("la temperatura es menos cinco grados"))
    }

    @Test
    fun digitRunsProtectedTermsAndExistingDigits() {
        assertEquals("el código es 4729.", SpanishSpokenNumbers.normalize("el código es cuatro siete dos nueve."))
        assertEquals(
            "fuimos a Cinco Hermanos y Siete Mares a las 4:30",
            SpanishSpokenNumbers.normalize(
                "fuimos a Cinco Hermanos y Siete Mares a las cuatro y media",
                protectedTerms = listOf("Siete Mares")
            )
        )
        assertEquals("ya tengo $1,200 y 25 puntos", SpanishSpokenNumbers.normalize("ya tengo $1,200 y veinticinco puntos"))
    }
}
