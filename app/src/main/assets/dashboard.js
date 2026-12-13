(() => {
    if (location.origin !== "https://www.strava.com" || !/^\/dashboard\/?$/.test(location.pathname)) return null;
    const data = document.getElementById("__NEXT_DATA__");
    const feed = data && JSON.parse(data.textContent).props?.pageProps?.dashboardData?.feed;
    if (!Array.isArray(feed?.entries)) return null;
    // Keep the entire web session in WebView. Only display fields go to Android.
    const entries = feed.entries.filter(e => e?.entity !== "FancyPromo").map(e => {
        const a = e?.activity;
        if (e?.entity !== "Activity" || !a) return {entity: "Other"};
        return {entity: "Activity", activity: {
            id: a.id, type: a.type, activityName: a.activityName,
            ownedByCurrentAthlete: a.ownedByCurrentAthlete,
            athlete: {athleteName: a.athlete?.athleteName},
            timeAndLocation: {displayDate: a.timeAndLocation?.displayDate,
                displayDateAtTime: a.timeAndLocation?.displayDateAtTime},
            stats: Array.isArray(a.stats) ? a.stats.map(s => ({key:s?.key, value:s?.value})) : [],
            kudosAndComments: {kudosCount: a.kudosAndComments?.kudosCount,
                commentCount: a.kudosAndComments?.comments?.length}
        }};
    });
    return {entries, pagination: {hasMore: feed.pagination?.hasMore === true}};
})()
