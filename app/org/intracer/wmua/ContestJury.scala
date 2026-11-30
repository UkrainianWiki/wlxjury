package org.intracer.wmua

import controllers.Greeting

case class ContestJury(id: Option[Long],
                       name: String,
                       year: Int,
                       country: String,
                       images: Option[String],
                       categoryId: Option[Long] = None,
                       monumentIdTemplate: Option[String] = None,
                       greeting: Greeting = Greeting(None, use = true),
                       campaign: Option[String] = None,
                       /** contest_jury.series_id (V109): the contest's series, if assigned. */
                       seriesId: Option[Long] = None,
                       /** contest_jury.retired_at IS NOT NULL (V109): its members have no access, and menus
                         * and lists leave it out (contest series plan §3.1).
                         */
                       retired: Boolean = false,
                       /** contest_jury.upload_first_day and upload_last_day (V121): the eligible upload
                         * period, both or neither; None: none (every contest before V121).
                         */
                       uploadFirstDay: Option[java.time.LocalDate] = None,
                       uploadLastDay: Option[java.time.LocalDate] = None,
                       /** contest_jury.timezone (V121): the IANA timezone its days are read in. */
                       timezone: String = UploadWindow.DefaultZone) extends HasId {
  //def localName = Messages("wiki.loves.earth." + country, year)(messages)
  def fullName = s"$name $year in $country"

  /** The contest's timezone; if this Java doesn't know the stored one, [[UploadWindow.FallbackZone]] (never throws). */
  def zone: java.time.ZoneId = UploadWindow.zoneOf(timezone).getOrElse(UploadWindow.FallbackZone)

  /** Its upload period as a round's window ([[UploadWindow.Contest]]), if it has one. */
  def uploadWindow: Option[UploadWindow] =
    for (first <- uploadFirstDay; last <- uploadLastDay)
      yield UploadWindow.of(UploadWindow.Contest, first, last, zone)

  def getImages: String = images.getOrElse("Category:Images from " + name)
}
