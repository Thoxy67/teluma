package com.thoxy.teluma

import com.thoxy.teluma.data.NameClean
import org.junit.Assert.assertEquals
import org.junit.Test

class NameCleanTest {
    private fun c(n: String) = NameClean.clean(n)

    @Test fun prefixes() {
        assertEquals("TF1", c("FR| TF1"))
        assertEquals("TF1", c("FR|TF1"))
        assertEquals("TF1", c("|FR| TF1"))
        assertEquals("TF1", c("FR: TF1"))
        assertEquals("TF1", c("FR : TF1"))
        assertEquals("TF1", c("FR:TF1"))
        assertEquals("TF1", c("[FR] TF1"))
        assertEquals("TF1", c("(FR) TF1"))
        assertEquals("TF1", c("FR ▎ TF1"))
        assertEquals("TF1", c("FR • TF1"))
        assertEquals("BBC One", c("UK: BBC One"))
        assertEquals("ESPN", c("US| ESPN"))
        assertEquals("Das Erste", c("DE - Das Erste"))
        assertEquals("Rai 1", c("IT: Rai 1"))
        assertEquals("MBC 1", c("AR: MBC 1"))
        assertEquals("RTS 1", c("EXYU: RTS 1"))
        assertEquals("TF1", c("VIP: FR: TF1"))
        assertEquals("TF1", c("FR| FHD| TF1"))
        assertEquals("TF1", c("4K| TF1"))
    }

    @Test fun suffixes() {
        assertEquals("TF1", c("TF1 HD"))
        assertEquals("TF1", c("TF1 FHD"))
        assertEquals("TF1", c("TF1 UHD"))
        assertEquals("TF1", c("TF1 4K"))
        assertEquals("TF1", c("TF1 HEVC"))
        assertEquals("TF1", c("TF1 H265"))
        assertEquals("TF1", c("TF1 H.265"))
        assertEquals("TF1", c("TF1 SD"))
        assertEquals("TF1", c("TF1 ᴴᴰ"))
        assertEquals("TF1", c("TF1ᴴᴰ"))
        assertEquals("TF1", c("TF1 ᶠᴴᴰ"))
        assertEquals("RMC Sport 1", c("RMC Sport 1 ᵁᴴᴰ"))
        assertEquals("TF1", c("TF1 (FHD)"))
        assertEquals("TF1", c("TF1 [HEVC]"))
        assertEquals("TF1", c("TF1 (1080p)"))
        assertEquals("TF1", c("TF1 |FR|"))
        assertEquals("TF1", c("TF1 (FR)"))
        assertEquals("TF1", c("TF1 [FR]"))
        assertEquals("TF1", c("TF1 - 4K"))
        assertEquals("TF1", c("TF1 | HD"))
        assertEquals("TF1", c("TF1 FHD HEVC"))
        assertEquals("TF1", c("TF1 [FHD] |FR|"))
        assertEquals("TF1", c("TF1 Ultra HD"))
        assertEquals("TF1", c("TF1 Full HD"))
        assertEquals("Sky Cinema Action", c("Sky Cinema Action 4K UHD"))
        assertEquals("Eurosport 1", c("Eurosport 1 FHD (FR)"))
    }

    @Test fun both() {
        assertEquals("TF1", c("FR| TF1 FHD"))
        assertEquals("BBC One", c("UK: BBC One HD"))
        assertEquals("ESPN", c("US| ESPN 4K"))
        assertEquals("beIN SPORTS 1", c("FR: beIN SPORTS 1 HD"))
        assertEquals("CANAL+ SPORT 360", c("FR| CANAL+ SPORT 360 FHD"))
        assertEquals("HD1", c("FR| HD1 FHD"))
        assertEquals("La 1", c("ES: La 1 HD"))
    }

    @Test fun noFalsePositives() {
        for (n in listOf("Canal+", "Canal+ Sport", "Canal+ Cinéma(s)", "TF1", "M6", "W9", "C8", "6ter", "France 2", "France 3 Paris",
                "NRJ 12", "RTL9", "TV5Monde", "BFM TV", "LCI", "Arte", "Gulli", "TMC", "TF1 Séries Films", "HD1", "HD", "4K",
                "E4 +1", "ITV +1", "Canal+ +1", "WWE Raw", "Paris Première", "La Chaîne Météo", "Science & Vie TV",
                "LCI - La Chaîne Info", "BFM - Paris", "TF1: Séries", "M6| Boutique", "Euro-Sport", "BBC One HD+", "24/24",
                "France 24", "RMC Découverte", "Sky Sport 1 - DE", "(FR)")) {
            assertEquals(n, c(n))
        }
    }

    @Test fun matchKeys() {
        assertEquals("tf1", NameClean.matchKey("FR| TF1 FHD"))
        assertEquals("tf1", NameClean.matchKey("TF1 HD"))
        assertEquals("tf1", NameClean.matchKey("tf1"))
        assertEquals("canalplus", NameClean.matchKey("Canal+ HD"))
        assertEquals("canal", NameClean.matchKey("Canal"))
        assertEquals("tf1seriesfilms", NameClean.matchKey("TF1 Séries Films"))
        assertEquals("e4plus1", NameClean.matchKey("UK: E4 +1 HD"))
        assertEquals("e4", NameClean.matchKey("E4"))
    }
}
