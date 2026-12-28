// Sürüm: yerel derlemede bu değer kullanılır; GitHub Actions modül başına otomatik artan sürüm verir.
version = 1

cloudstream {
    description = "HDFilmCehennemi film ve dizilerini dinamik adres ve Cloudflare desteğiyle sunar. Adres sources.json'dan gelir."
    authors = listOf("keyiflerolsun", "hexated", "PersonalCloudStreamRepo")

    /**
     * 0: Down, 1: Ok, 2: Slow, 3: Beta-only
     */
    status = 1

    tvTypes = listOf("Movie", "TvSeries")
    language = "tr"
}
