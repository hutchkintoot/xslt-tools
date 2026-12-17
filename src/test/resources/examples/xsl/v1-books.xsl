<?xml version="1.0" encoding="UTF-8"?>
<!-- XSLT 1.0: Muenchian grouping with xsl:key -->
<xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
  <xsl:output method="html" indent="yes"/>

  <xsl:param name="title" select="'Books by genre'"/>
  <xsl:key name="by-genre" match="book" use="genre"/>

  <xsl:template match="/">
    <html>
      <body>
        <h1><xsl:value-of select="$title"/></h1>
        <xsl:for-each select="library/book[generate-id() = generate-id(key('by-genre', genre)[1])]">
          <xsl:sort select="genre"/>
          <h2><xsl:value-of select="genre"/></h2>
          <ul>
            <xsl:apply-templates select="key('by-genre', genre)"/>
          </ul>
        </xsl:for-each>
      </body>
    </html>
  </xsl:template>

  <xsl:template match="book">
    <xsl:variable name="label" select="concat(title, ' (', @year, ')')"/>
    <li class="{@lang}"><xsl:value-of select="$label"/></li>
  </xsl:template>
</xsl:stylesheet>
