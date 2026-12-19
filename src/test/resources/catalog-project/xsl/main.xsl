<?xml version="1.0" encoding="UTF-8"?>
<!-- Modules and a document reached through the project's XML catalog -->
<xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                xmlns:my="urn:example:my">
  <xsl:include href="https://example.invalid/lib/common.xsl"/>
  <xsl:include href="https://example.invalid/more/extra.xsl"/>
  <xsl:output method="text"/>

  <xsl:template match="/doc">
    <xsl:call-template name="banner"/>
    <xsl:call-template name="extra"/>
    <xsl:value-of select="my:greet(@to)"/>
    <xsl:text>&#10;</xsl:text>
    <xsl:value-of select="document('https://example.invalid/data/info.xml')/info"/>
    <xsl:text>&#10;</xsl:text>
    <xsl:value-of select="."/>
  </xsl:template>
</xsl:stylesheet>
