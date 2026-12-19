<?xml version="1.0" encoding="UTF-8"?>
<!-- XSLT 3.0: xsl:key and xsl:analyze-string -->
<xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
  <xsl:output method="text"/>

  <xsl:key name="by-genre" match="book" use="genre"/>

  <xsl:template match="/library">
    <xsl:for-each select="book">
      <xsl:analyze-string select="title" regex="^(The) (\w+)">
        <xsl:matching-substring>
          <xsl:value-of select="regex-group(2)"/>
        </xsl:matching-substring>
        <xsl:non-matching-substring>
          <xsl:value-of select="."/>
        </xsl:non-matching-substring>
      </xsl:analyze-string>
      <xsl:text>&#10;</xsl:text>
    </xsl:for-each>
  </xsl:template>
</xsl:stylesheet>
