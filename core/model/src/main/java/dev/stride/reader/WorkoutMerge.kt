package dev.stride.reader

/*
 * How two versions of one workout become one. All the rules are here, so a new field of Workout is decided in one
 * file; WorkoutMergeTest fails until the field is either shared or listed as the card's own.
 *
 * Shared fields follow the workout to every list. The rest describe one entry of one list (its date line, its
 * position, the awards the feed picked) and stay with that entry.
 */

// The shared fields of [newer] over this entry. A blank field means that its source does not carry it, unless the
// owner has just edited the workout: then [exact] says that an empty description or gear is the new value.
fun Workout.withShared(newer: Workout, exact: Boolean = false): Workout = copy(
    title = newer.title.ifBlank { title },
    description = if (exact) newer.description else newer.description.ifBlank { description },
    gear = if (exact) newer.gear else newer.gear.ifBlank { gear },
    sport = newer.sport.ifBlank { sport },
    sportCode = newer.sportCode ?: sportCode,
    race = newer.race ?: race,
    photos = if (exact || newer.mine) newer.photos else newer.photos.ifEmpty { photos },
    author = newer.author.ifBlank { author },
    athleteId = newer.athleteId ?: athleteId,
    avatar = newer.avatar ?: avatar,
    device = newer.device.ifBlank { device },
    mapUrl = newer.mapUrl ?: mapUrl,
    darkMapUrl = newer.darkMapUrl ?: darkMapUrl,
    mine = newer.mine,
    // Each source shows its own set of cells: a feed card has three, the page has all of them. [numbers] are merged.
    metrics = metrics.ifEmpty { newer.metrics },
    numbers = if (newer.numbers == null) numbers else stats.mergePage(newer.numbers)
).withSocial(newer)

private fun Workout.withSocial(newer: Workout) = copy(kudos = newer.kudos, liked = newer.liked, canLike = newer.canLike,
    commentsEnabled = newer.commentsEnabled, comments = newer.comments, thread = newer.thread)

/**
 * The card after its activity page loaded. [opened] is the card as it was when the page was asked for; a kudo or
 * comment made since then stays, everything else comes from the page when it has it.
 */
fun Workout.withPage(opened: Workout, page: Workout): Workout {
    val nowLiked = liked || page.liked
    val localThreadChanged = thread != opened.thread
    return withShared(page).copy(
        // The page does not always name the sport.
        sport = sport, sportCode = sportCode,
        photos = if (page.mine) page.photos else photos,
        numbers = if (page.numbers == null && numbers == null) null else stats.mergePage(page.stats),
        liked = nowLiked,
        canLike = if (nowLiked) false else page.canLike,
        kudos = if (liked && !opened.liked) maxOf(kudos, page.kudos) else page.kudos,
        comments = if (localThreadChanged) comments else page.comments,
        thread = if (localThreadChanged) thread else page.thread
    )
}

// A fresh feed card over what is known. The feed has a preview of the discussion and omits page-only fields.
fun Workout.withCard(card: Workout): Workout {
    // The feed may still come from before the accepted kudo.
    val ahead = liked && !card.liked
    return card.copy(
        gear = card.gear.ifBlank { gear },
        device = card.device.ifBlank { device },
        race = card.race ?: race,
        numbers = if (numbers == null) card.numbers else stats.mergePage(card.stats),
        liked = ahead || card.liked,
        canLike = !ahead && card.canLike,
        kudos = if (ahead) maxOf(kudos, card.kudos) else card.kudos,
        thread = if (card.comments == comments && thread.size > card.thread.size) thread else card.thread
    )
}

fun Workout.withEdit(saved: Workout, changes: Changes) = copy(title = saved.title,
    description = saved.description, sport = saved.sport, gear = saved.gear, sportCode = changes.sport,
    photos = saved.photos, race = saved.race)

fun Workout.withKudo() = if (liked) this else copy(kudos = kudos + 1, liked = true, canLike = false)
