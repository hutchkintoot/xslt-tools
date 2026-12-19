<?xml version="1.0" encoding="UTF-8"?>
<xsl:stylesheet version="3.0"
    xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
    xmlns:ex="urn:x-ex"
    exclude-result-prefixes="#all">

  <xsl:template name="xsl:initial-template">
    <xsl:variable name="word" select="'hello'"/>
    <out>
      <xsl:value-of select="ex:shout($word)"/>
    </out>
  </xsl:template>

</xsl:stylesheet>
