<?xml version="1.0" encoding="UTF-8"?>
<!-- Runs under Saxon (backwards-compatible mode) but would fail on an XSLT 1.0 processor. -->
<xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
  <xsl:template match="/">
    <xsl:for-each-group select="//book" group-by="genre">
      <g><xsl:value-of select="upper-case(current-grouping-key())"/></g>
    </xsl:for-each-group>
  </xsl:template>
</xsl:stylesheet>
