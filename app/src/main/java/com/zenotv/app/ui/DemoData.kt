package com.zenotv.app.ui

import android.content.Context
import com.zenotv.app.ZenoTvApp
import com.zenotv.app.data.ChannelEntity
import com.zenotv.app.data.EpisodeEntity
import com.zenotv.app.data.FavoriteEntity
import com.zenotv.app.data.MovieEntity
import com.zenotv.app.data.PackageEntity
import com.zenotv.app.data.ProfileEntity
import com.zenotv.app.data.SeriesEntity
import org.json.JSONArray

/**
 * Demo content — the EXACT dataset of the interactive prototype
 * (index.html PROFILES / PACKAGES / MOVIES / SERIES / MOVIE_PKGS /
 * SERIES_PKGS), so app screenshots can be compared 1:1 with the
 * prototype screenshots: 2 profiles, 12 packages, 88 channels
 * (54 + 34), 8 movies, 8 series + episodes, 3 favorites.
 *
 * Cast & director are reproduced with the prototype's own formulas
 * (hashStr over the prototype item id, CAST_NAMES, roles cycling),
 * so the detail screens show the same cast as the prototype.
 */
object DemoData {

    const val P1_ID = "demo-p1"
    const val P2_ID = "demo-p2"

    private const val PREFS = "zeno_tv_demo"
    private const val KEY_SEEDED = "seeded"

    fun isSeeded(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SEEDED, false)

    // --- Prototype hash (JS: h = (h*31 + charCode) >>> 0) ---
    fun hashStr(s: String): Long {
        var h = 0L
        for (c in s) h = (h * 31 + c.code) and 0xFFFFFFFFL
        return h
    }

    private val CAST_NAMES = listOf(
        "Karim Bensaïd", "Lina Mansour", "Yanis Cherif", "Sofia Amrani",
        "Mehdi Larbi", "Nour Haddad", "Adam Belkacem", "Inès Khelifi",
        "Rayan Boumediene", "Maya Saïdi", "Walid Mansouri", "Sara Benali",
        "Omar Cherkaoui", "Léa Fontaine", "Hugo Lambert", "Chloé Marchand",
        "Nolan Petit", "Jade Moreau", "Louis Fabre", "Emma Roux"
    )

    private val EP_TITLES = listOf(
        "Le Serment", "Les Ombres du Passé", "La Trahison", "Nuit de Cendres",
        "L'Héritier", "Sables Mouvants", "La Dernière Frontière", "Le Pacte Secret",
        "Révélations", "Le Choix", "Le Retour", "Les Chaînes Brisées",
        "L'Aube Nouvelle", "Le Prix du Pouvoir", "Dernier Souffle", "La Frontière"
    )

    /** Director of a demo item (prototype id, e.g. "m1"). */
    fun directorFor(protoId: String): String = CAST_NAMES[(hashStr(protoId) % 20).toInt()]

    /** 6 cast names of a demo item, in prototype order. */
    fun castFor(protoId: String): List<String> {
        val start = (hashStr(protoId) % 20).toInt()
        return (0 until 6).map { CAST_NAMES[(start + it * 3) % 20] }
    }

    /** Cast role index for the i-th cast member (prototype: roles[(start+i)%6]). */
    fun castRoleIndex(protoId: String, i: Int): Int {
        val start = (hashStr(protoId) % 20).toInt()
        return (start + i) % 6
    }

    // --- Dataset ----------------------------------------------------------

    private data class Pkg(val id: String, val profile: String, val name: String, val base: String,
        val ini: String, val count: Int, val q: String, val hue: Int)

    private val PACKAGES = listOf(
        Pkg("bein-sd", "p2", "BEIN SPORTS SD", "BEIN SPORTS", "B", 9, "SD", 262),
        Pkg("bein-hd", "p1", "BEIN SPORTS HD", "BEIN SPORTS", "B", 9, "FHD", 270),
        Pkg("bein-4k", "p2", "BEIN SPORTS 4K", "BEIN SPORTS", "B", 9, "4K", 278),
        Pkg("alwan", "p2", "ALWAN SPORTS", "ALWAN SPORTS", "A", 6, "FHD", 205),
        Pkg("stars", "p1", "STARS PLAY", "STARS PLAY", "SP", 8, "FHD", 32),
        Pkg("stars-4k", "p1", "STARS PLAY 4K", "STARS PLAY", "SP", 8, "4K", 40),
        Pkg("stars-hd", "p1", "STARS PLAY HD", "STARS PLAY", "SP", 8, "FHD", 48),
        Pkg("kass-hd", "p2", "AL KASS HD", "AL KASS", "AK", 5, "FHD", 150),
        Pkg("kass-4k", "p2", "AL KASS 4K", "AL KASS", "AK", 5, "4K", 158),
        Pkg("osn", "p1", "OSN MOVIES", "OSN MOVIES", "O", 7, "FHD", 300),
        Pkg("mbc", "p1", "MBC GROUP", "MBC", "M", 8, "FHD", 190),
        Pkg("france", "p1", "FRANCE TV", "FRANCE", "F", 6, "FHD", 222)
    )

    private data class Movie(
        val id: String, val profile: String, val vpkg: String, val title: String,
        val year: Int, val rate: Float, val q: String, val hue: Int, val ini: String,
        val genre: String, val durMin: Int, val desc: String
    )

    private val MOVIES = listOf(
        Movie("m1", "p1", "mv-aven-p1", "Le Dernier Phare", 2024, 8.6f, "4K", 210, "LP", "Aventure", 112,
            "Sur une côte battue par les tempêtes, le dernier gardien de phare découvre un message vieux d'un siècle qui va bouleverser sa vie et celle du village."),
        Movie("m2", "p1", "mv-dram-p1", "Nuit sur la Médina", 2023, 8.2f, "FHD", 28, "NM", "Drame", 98,
            "Une nuit dans les ruelles de la médina, deux destins se croisent entre les échoppes fermées et les toits éclairés par la lune."),
        Movie("m3", "p2", "mv-act-p2", "Vitesse Zéro", 2024, 8.9f, "4K", 350, "VZ", "Action", 125,
            "Un pilote de course illégale accepte un dernier contrat : traverser le pays en une nuit sans jamais s'arrêter."),
        Movie("m4", "p1", "mv-fant-p1", "Le Jardin Secret", 2022, 7.8f, "FHD", 130, "JS", "Fantastique", 107,
            "Derrière un mur de pierres, une enfant découvre un jardin qui ne fleurit que pour ceux qui savent écouter."),
        Movie("m5", "p1", "mv-sf-p1", "Horizon Perdu", 2025, 8.9f, "4K", 200, "HP", "Science-Fiction", 136,
            "En 2140, la dernière station orbitale reçoit un signal impossible. Une équipe part explorer la frontière du système solaire."),
        Movie("m6", "p1", "mv-aven-p1", "Opération Phénix", 2023, 7.9f, "FHD", 15, "OP", "Action", 118,
            "Un ancien agent est rappelé pour une mission délicate : infiltrer un réseau international avant une attaque imminente."),
        Movie("m7", "p2", "mv-act-p2", "Les Sables du Temps", 2024, 8.4f, "4K", 40, "ST", "Aventure", 155,
            "Trois générations de nomades traversent le désert pour retrouver un puits mythique. Une fresque sur la mémoire et la survie."),
        Movie("m8", "p1", "mv-dram-p1", "Code Impérial", 2024, 8.1f, "4K", 265, "CI", "Espionnage", 129,
            "Un cryptographe déchiffre par erreur un message capable de renverser un gouvernement. La course-poursuite commence.")
    )

    private data class Series(
        val id: String, val profile: String, val vpkg: String, val title: String,
        val year: Int, val seasons: Int, val episodes: Int, val rate: Float,
        val q: String, val hue: Int, val ini: String, val genre: String, val desc: String
    )

    private val SERIES = listOf(
        Series("s1", "p1", "sv-dram-p1", "Les Rives du Sud", 2024, 2, 16, 8.6f, "4K", 190, "RS", "Drame",
            "Au bord d'un fleuve qui divise deux familles, les secrets remontent à la surface génération après génération."),
        Series("s2", "p1", "sv-pol-p1", "Enquête Capitale", 2023, 3, 24, 8.5f, "FHD", 255, "EC", "Policier",
            "Une commissaire et son équipe traquent les affaires que personne ne veut rouvrir dans la capitale."),
        Series("s3", "p1", "sv-com-p1", "Familles d'Ici", 2024, 1, 10, 8.1f, "FHD", 45, "FI", "Comédie",
            "Trois familles voisines, un immeuble, et mille petites histoires du quotidien racontées avec humour."),
        Series("s4", "p1", "sv-sf-p1", "Orbitale", 2025, 2, 12, 8.8f, "4K", 285, "OR", "Science-Fiction",
            "À bord d'une station en orbite basse, l'équipage découvre que la Terre ne répond plus comme avant."),
        Series("s5", "p2", "sv-hist-p2", "Dynastie du Sud", 2024, 3, 24, 9.0f, "4K", 35, "DS", "Drame historique",
            "Le destin d'une famille déchirée entre l'héritage du désert et les intrigues de palais, jusqu'au point de rupture."),
        Series("s6", "p1", "sv-pol-p1", "Les Oubliés", 2023, 4, 32, 8.8f, "4K", 230, "LO", "Mystère",
            "Dans un village rayé des cartes, chaque habitant a oublié son passé. Une journaliste décide de le reconstituer."),
        Series("s7", "p2", "sv-hist-p2", "La Citadelle", 2025, 2, 16, 8.3f, "4K", 160, "LC", "Fantastique",
            "La dernière forteresse résiste depuis mille ans. Mais cette année, une fissure apparaît dans le mur."),
        Series("s8", "p1", "sv-com-p1", "Sahara Secret", 2024, 1, 8, 8.1f, "FHD", 50, "SS", "Documentaire",
            "Un voyage filmé au plus près des dunes, à la rencontre des peuples du désert et de leurs traditions millénaires.")
    )

    private val MOVIE_PKGS = listOf(
        "mv-aven-p1" to ("ACTION & AVENTURE" to "p1"),
        "mv-fant-p1" to ("FANTASTIQUE" to "p1"),
        "mv-act-p2" to ("ACTION & AVENTURE" to "p2"),
        "mv-dram-p1" to ("DRAMES & THRILLERS" to "p1"),
        "mv-sf-p1" to ("SCIENCE-FICTION" to "p1")
    )
    private val SERIES_PKGS = listOf(
        "sv-dram-p1" to ("DRAMES" to "p1"),
        "sv-com-p1" to ("COMÉDIE & DOCUMENTAIRE" to "p1"),
        "sv-hist-p2" to ("HISTOIRE & FANTASTIQUE" to "p2"),
        "sv-pol-p1" to ("POLICIER & MYSTÈRE" to "p1"),
        "sv-sf-p1" to ("SCIENCE-FICTION" to "p1")
    )

    // --- Seeding ----------------------------------------------------------

    /**
     * Seeds the whole prototype demo dataset into the Room database.
     * Returns (channels, films, series) counts. No-op if already seeded.
     */
    suspend fun seed(context: Context): Triple<Int, Int, Int> {
        val db = ZenoTvApp.db
        if (db.profileDao().byId(P1_ID) != null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SEEDED, true).apply()
            return Triple(88, 8, 8)
        }
        val now = System.currentTimeMillis()
        val profileDao = db.profileDao()
        val catalogDao = db.catalogDao()
        val favoriteDao = db.favoriteDao()

        profileDao.upsert(ProfileEntity(
            id = P1_ID, name = "Abonnement Principal", sourceType = "M3U_URL",
            sourceRef = "http://principal.exemple.com/liste.m3u", enabled = true,
            createdAt = now, lastImportAt = now,
            packagesCount = 7, channelsCount = 54, filmsCount = 6, seriesCount = 6
        ))
        profileDao.upsert(ProfileEntity(
            id = P2_ID, name = "Abonnement Sport", sourceType = "M3U8_URL",
            sourceRef = "http://sport.exemple.com/flux.m3u8", enabled = true,
            createdAt = now + 1, lastImportAt = now,
            packagesCount = 5, channelsCount = 34, filmsCount = 2, seriesCount = 2
        ))

        val pkgs = mutableListOf<PackageEntity>()
        PACKAGES.forEachIndexed { idx, p ->
            pkgs += PackageEntity(
                id = "demo-pkg-${p.id}", profileId = if (p.profile == "p1") P1_ID else P2_ID,
                sourcePackageId = p.name, name = p.name, kind = "CHANNEL",
                sortOrder = idx, originSortOrder = idx
            )
        }
        MOVIE_PKGS.forEachIndexed { idx, (id, pair) ->
            pkgs += PackageEntity(
                id = "demo-pkg-$id", profileId = if (pair.second == "p1") P1_ID else P2_ID,
                sourcePackageId = pair.first, name = pair.first, kind = "MOVIE",
                sortOrder = idx, originSortOrder = idx
            )
        }
        SERIES_PKGS.forEachIndexed { idx, (id, pair) ->
            pkgs += PackageEntity(
                id = "demo-pkg-$id", profileId = if (pair.second == "p1") P1_ID else P2_ID,
                sourcePackageId = pair.first, name = pair.first, kind = "SERIES",
                sortOrder = idx, originSortOrder = idx
            )
        }
        catalogDao.upsertPackages(pkgs)

        val channels = mutableListOf<ChannelEntity>()
        PACKAGES.forEach { p ->
            val profileId = if (p.profile == "p1") P1_ID else P2_ID
            for (i in 0 until p.count) {
                channels += ChannelEntity(
                    id = "demo-ch-${p.id}-${i + 1}", profileId = profileId,
                    packageId = "demo-pkg-${p.id}",
                    sourceUrl = "https://demo.zenotv.local/${p.id}-${i + 1}",
                    name = "${p.base} ${i + 1}", channelNumber = i + 1,
                    sortOrder = i, originSortOrder = i, originPackageId = "demo-pkg-${p.id}"
                )
            }
        }
        catalogDao.upsertChannels(channels)

        val movies = MOVIES.mapIndexed { idx, m ->
            val castJson = JSONArray(castFor(m.id)).toString()
            MovieEntity(
                id = "demo-${m.id}", profileId = if (m.profile == "p1") P1_ID else P2_ID,
                packageId = "demo-pkg-${m.vpkg}",
                sourceUrl = "https://demo.zenotv.local/${m.id}", title = m.title,
                rating = m.rate, year = m.year, durationSec = m.durMin * 60L,
                genres = m.genre, director = directorFor(m.id), castJson = castJson,
                synopsis = m.desc, sortOrder = idx, originSortOrder = idx,
                originPackageId = "demo-pkg-${m.vpkg}"
            )
        }
        catalogDao.upsertMovies(movies)

        val seriesList = SERIES.mapIndexed { idx, s ->
            val castJson = JSONArray(castFor(s.id)).toString()
            SeriesEntity(
                id = "demo-${s.id}", profileId = if (s.profile == "p1") P1_ID else P2_ID,
                packageId = "demo-pkg-${s.vpkg}",
                sourceUrl = "https://demo.zenotv.local/${s.id}-s1e1", title = s.title,
                rating = s.rate, year = s.year, genres = s.genre,
                director = directorFor(s.id), castJson = castJson, synopsis = s.desc,
                seasonsCount = s.seasons, sortOrder = idx, originSortOrder = idx,
                originPackageId = "demo-pkg-${s.vpkg}"
            )
        }
        catalogDao.upsertSeriesList(seriesList)

        // Episodes: declared totals, distributed evenly over seasons.
        // Titles follow the prototype sequence (EP_TITLES from hash start);
        // durations follow the prototype formula 42 + hash % 17 minutes.
        val episodes = mutableListOf<EpisodeEntity>()
        SERIES.forEach { s ->
            val perSeason = s.episodes / s.seasons
            val extra = s.episodes % s.seasons
            for (seasonIdx in 0 until s.seasons) {
                val count = perSeason + if (seasonIdx < extra) 1 else 0
                val start = ((hashStr(s.id) + seasonIdx * 5) % 16).toInt()
                for (i in 0 until count) {
                    val durMin = 42 + (hashStr("${s.id}$i$seasonIdx") % 17).toInt()
                    episodes += EpisodeEntity(
                        id = "demo-ep-${s.id}-s${seasonIdx + 1}e${i + 1}",
                        seriesId = "demo-${s.id}", seasonNumber = seasonIdx + 1,
                        episodeNumber = i + 1,
                        title = EP_TITLES[(start + i) % 16],
                        durationSec = durMin * 60L,
                        sourceUrl = "https://demo.zenotv.local/${s.id}-s${seasonIdx + 1}e${i + 1}"
                    )
                }
            }
        }
        catalogDao.upsertEpisodes(episodes)

        // Favorites (prototype screenshot 08): BEIN SPORTS 1, Le Dernier Phare, Les Rives du Sud.
        favoriteDao.insert(FavoriteEntity("CHANNEL", "demo-ch-bein-hd-1"))
        favoriteDao.insert(FavoriteEntity("MOVIE", "demo-m1"))
        favoriteDao.insert(FavoriteEntity("SERIES", "demo-s1"))

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SEEDED, true).apply()
        return Triple(channels.size, movies.size, seriesList.size)
    }
}
